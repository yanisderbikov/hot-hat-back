"""Shared private CPU worker for the seven new voices. One loaded engine at a time."""
import asyncio,gc,hmac,logging,os,re,time,threading
from pathlib import Path
from fastapi import FastAPI,HTTPException,Request,Response
from bogdan_upload import ArchiveUpload,CHUNK_BYTES
from stream import Engine,block_bytes
import voices_store as store

log=logging.getLogger("voices")
app=FastAPI(docs_url=None,redoc_url=None,openapi_url=None)
root=Path(os.getenv("RVC_CACHE_DIR","/tmp/private-rvc-voices"))
lock=asyncio.Lock()
uploads={p:ArchiveUpload(root/"uploads"/(p+".part"),m["bytes"]) for p,m in store.PROFILES.items()}
upload_locks={p:asyncio.Lock() for p in uploads}
engine=None
loaded=None
# Immutable verified files are independent of the heavyweight inference engine.
# Cache on disk only: no extra loaded models or extra audio memory.
file_locks={p:threading.Lock() for p in store.PROFILES}
prepared_files={}
verified_profiles=set()
conference_preparation=None
feature_lock=threading.Lock()
shared_features=None
CALL_PROFILES=("vini","toretto","dasha","ghost")

def prepare_files(profile):
    with file_locks[profile]:
        cached=prepared_files.get(profile)
        if cached is not None and all(p.is_file() for p in cached):
            return cached
        started=time.monotonic()
        files=store.prepare_files(profile,root/"models")
        prepared_files[profile]=files
        log.warning("VOICE_FILES_READY profile=%s elapsed_ms=%d",profile,round((time.monotonic()-started)*1000))
        return files

def prepare_features():
    global shared_features
    with feature_lock:
        if shared_features is None:
            started=time.monotonic()
            import torch
            from infer.hubert import load_hubert_model
            torch.set_num_threads(max(1,min(4,int(os.getenv("RVC_CPU_THREADS","2")))))
            shared_features=load_hubert_model(torch.device("cpu"),False)
            log.warning("VOICE_SHARED_FEATURES_READY elapsed_ms=%d",round((time.monotonic()-started)*1000))
        return shared_features

async def prepare_conference_assets():
    # Reuse the exact model already packaged in the container. Parallelize
    # local feature-model loading and private archive I/O without inference.
    if active_streams():return
    results=await asyncio.gather(asyncio.to_thread(prepare_features),prepare_conference_files(),return_exceptions=True)
    for result in results:
        if isinstance(result,Exception):log.warning("VOICE_PREFETCH_FAILED %s",type(result).__name__)

def active_streams():
    current=engine
    return current is not None and any(time.monotonic()-s["time"]<15 for s in list(current.streams.values()))

async def prepare_conference_files():
    for profile in CALL_PROFILES:
        # Never evict a live engine or perform extra model inference.
        # Stop background preparation if audio processing has begun.
        if active_streams():break
        try:
            await asyncio.to_thread(prepare_files,profile)
        except Exception:
            log.exception("Voice file prefetch failed profile=%s",profile)

def auth(request,profile=None):
    token=os.getenv("HOT_HAT_RVC_TOKEN","")
    if not token or not hmac.compare_digest(request.headers.get("authorization",""),"Bearer "+token):
        raise HTTPException(401,"Unauthorized")
    if profile is not None and profile not in store.PROFILES: raise HTTPException(404,"Unknown voice")

def load(profile):
    global engine,loaded
    if engine is not None and loaded==profile: return engine
    if active_streams():
        raise HTTPException(503,"Another voice is processing")
    engine=None;loaded=None;gc.collect()
    started=time.monotonic()
    model,index=store.prepare(profile,root/"models",prepared=prepare_files(profile))
    candidate=Engine(model,index,feature_model=prepare_features());candidate.warmup()
    log.warning("VOICE_ENGINE_READY profile=%s elapsed_ms=%d",profile,round((time.monotonic()-started)*1000))
    engine=candidate;loaded=profile
    return engine

@app.get("/health")
async def health(): return {"status":"ok","profiles":len(store.PROFILES)}

async def read_availability():
    results=await asyncio.gather(*(asyncio.to_thread(store.verified,p) for p in store.PROFILES),return_exceptions=True)
    ready=[p for p,r in zip(store.PROFILES,results) if r is True]
    errors=[p+":"+type(r).__name__ for p,r in zip(store.PROFILES,results) if isinstance(r,Exception)]
    log.warning("VOICE_CATALOG ready=%s missing=%s errors=%s",",".join(ready),",".join(p for p,r in zip(store.PROFILES,results) if r is False),",".join(errors))
    if errors:raise HTTPException(503,"Voice storage status unavailable")
    return {"profiles":ready}

@app.on_event("startup")
async def check_catalog_on_start():
    async def probe():
        try:await read_availability()
        except Exception:log.warning("VOICE_CATALOG_STARTUP_UNAVAILABLE")
    asyncio.create_task(probe())

@app.post("/prepare-conference")
async def prepare_conference(request:Request):
    global conference_preparation
    auth(request)
    if conference_preparation is None or conference_preparation.done():
        conference_preparation=asyncio.create_task(prepare_conference_assets())
    return {"accepted":True}

@app.get("/available")
async def available(request:Request):
    auth(request)
    return await read_availability()

@app.post("/{profile}/archive/status")
async def status(profile:str,request:Request):
    auth(request,profile);m=store.spec(profile)
    async with upload_locks[profile]:
        stored=await asyncio.to_thread(store.exists,profile)
        return {"stored":stored,"offset":m["bytes"] if stored else uploads[profile].offset(),"chunkBytes":CHUNK_BYTES,"bytes":m["bytes"],"sha256":m["sha256"]}

@app.post("/{profile}/archive/chunk")
async def chunk(profile:str,request:Request):
    auth(request,profile);m=store.spec(profile)
    try:
        offset=int(request.query_params.get("offset",""));length=int(request.headers.get("content-length",""))
        if offset<0 or offset>=m["bytes"] or offset%CHUNK_BYTES or length!=min(CHUNK_BYTES,m["bytes"]-offset):raise ValueError()
    except ValueError:raise HTTPException(400,"Invalid chunk")
    raw=bytearray()
    async for part in request.stream():
        raw.extend(part)
        if len(raw)>length:raise HTTPException(413,"Chunk too large")
    if len(raw)!=length:raise HTTPException(400,"Incomplete chunk")
    async with upload_locks[profile]:
        try:return {"offset":await asyncio.to_thread(uploads[profile].append,offset,bytes(raw))}
        except ValueError:raise HTTPException(409,"Offset mismatch")

@app.post("/{profile}/archive/finish")
async def finish(profile:str,request:Request):
    auth(request,profile);m=store.spec(profile)
    async with upload_locks[profile]:
        if await asyncio.to_thread(store.exists,profile):
            uploads[profile].reset()
            return {"stored":True,"sha256":m["sha256"],"bytes":m["bytes"]}
        if uploads[profile].offset()!=m["bytes"]:raise HTTPException(409,"Incomplete archive")
        try:
            result=await asyncio.to_thread(store.store,profile,uploads[profile].path)
            uploads[profile].reset()
            log.warning("VOICE_ARCHIVE_STORED profile=%s sha256=%s",profile,m["sha256"])
            return result
        except ValueError:
            uploads[profile].reset();raise HTTPException(400,"Archive digest mismatch")
        except Exception:
            log.exception("Voice archive storage failed profile=%s",profile);raise HTTPException(503,"Storage unavailable")

@app.post("/{profile}/warmup")
async def warmup(profile:str,request:Request):
    auth(request,profile)
    async with lock:
        try:
            await asyncio.to_thread(load,profile)
            if profile not in verified_profiles:
                if not await asyncio.to_thread(store.verified,profile):
                    await asyncio.to_thread(store.mark_verified,profile)
                verified_profiles.add(profile)
            log.warning("VOICE_READY profile=%s sha256=%s",profile,store.spec(profile)["sha256"])
            return {"ready":True,"profile":profile,"sha256":store.spec(profile)["sha256"]}
        except HTTPException: raise
        except Exception:
            log.exception("Voice initialization failed profile=%s",profile);raise HTTPException(503,"Model unavailable")

@app.post("/{profile}/close")
async def close(profile:str,request:Request):
    auth(request,profile);sid=request.headers.get("x-stream-id","")
    if not re.fullmatch("[0-9a-f]{32}",sid):raise HTTPException(400,"Invalid stream")
    async with lock:
        if loaded==profile and engine is not None:engine.streams.pop(sid,None)
    return {"closed":True}

@app.post("/{profile}/convert")
async def convert(profile:str,request:Request):
    auth(request,profile)
    try:
        rate=int(request.headers.get("x-sample-rate",""));seq=int(request.headers.get("x-sequence",""));sid=request.headers.get("x-stream-id","")
        expected=block_bytes(rate)
        if not re.fullmatch("[0-9a-f]{32}",sid) or not 0<=seq<1000000 or int(request.headers.get("content-length",""))!=expected:raise ValueError()
    except ValueError:raise HTTPException(400,"Invalid PCM")
    raw=bytearray()
    async for part in request.stream():
        raw.extend(part)
        if len(raw)>expected:raise HTTPException(413,"PCM too large")
    if len(raw)!=expected:raise HTTPException(400,"Wrong PCM size")
    # Browser sends sequential blocks for new voices; reject unordered requests.
    async with lock:
        if engine is None or loaded!=profile:raise HTTPException(503,"Warm up requested voice first")
        try:
            pcm=await asyncio.to_thread(engine.process,sid,seq,rate,bytes(raw))
            return Response(pcm,media_type="application/octet-stream")
        except ValueError:raise HTTPException(400,"Invalid stream sequence")
        except Exception:
            log.exception("Voice conversion failed profile=%s",profile);raise HTTPException(503,"Conversion failed")

if __name__=="__main__":
    import socket,uvicorn
    listener=socket.socket(socket.AF_INET6,socket.SOCK_STREAM)
    listener.setsockopt(socket.SOL_SOCKET,socket.SO_REUSEADDR,1);listener.setsockopt(socket.IPPROTO_IPV6,socket.IPV6_V6ONLY,0)
    listener.bind(("::",int(os.getenv("PORT","8080"))));listener.listen(128)
    uvicorn.Server(uvicorn.Config(app,access_log=False)).run(sockets=[listener])

