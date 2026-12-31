"""Private CPU voice pool: resident profile engines with shared HuBERT and isolated streams."""
import asyncio,gc,hmac,logging,os,re,time,threading
from pathlib import Path
from contextlib import contextmanager
from fastapi import FastAPI,HTTPException,Request,Response
from bogdan_upload import ArchiveUpload,CHUNK_BYTES
from stream import run_inference, Engine,block_bytes,pcm_block_ms,cpu_threads,compute_concurrency,sustainable
from index_vectors import release_idle_allocations
import voices_store as store

log=logging.getLogger("voices")
app=FastAPI(docs_url=None,redoc_url=None,openapi_url=None)
root=Path(os.getenv("RVC_CACHE_DIR","/tmp/private-rvc-voices"))
locks={p:asyncio.Lock() for p in store.PROFILES}
# Independent profiles can infer concurrently; preserve stream order per model.
compute_slots=asyncio.Semaphore(1) # until first engine calibrates CPU capacity
model_init_lock=asyncio.Lock()

class SpeechPriority:
    """Live requests never wait for the whole calibration of an unrelated voice."""
    def __init__(self):
        self.condition=threading.Condition()
        self.live=0
        self.resume_at=0.

    @contextmanager
    def live_block(self):
        with self.condition:self.live+=1
        try:yield
        finally:
            with self.condition:
                self.live-=1
                self.resume_at=time.monotonic()+.08
                self.condition.notify_all()

    def before_probe(self):
        # Called from the separate initialization worker only, never the loop.
        with self.condition:
            while self.live or time.monotonic()<self.resume_at:
                self.condition.wait(None if self.live else max(.001,self.resume_at-time.monotonic()))

priority=SpeechPriority()
requested_profiles=set()
uploads={p:ArchiveUpload(root/"uploads"/(p+".part"),m["bytes"]) for p,m in store.PROFILES.items()}
upload_locks={p:asyncio.Lock() for p in uploads}
engines={}
last_used={}
# Only the verified weights and retrieval index are profile-specific.
# The shared HuBERT is immutable during inference.
# Immutable verified files are independent of the heavyweight inference engine.
# Cache archive files and retain actual initialized engines until the worker sleeps.
file_locks={p:threading.Lock() for p in store.PROFILES}
prepared_files={}
verified_profiles=set()
conference_preparation=None
preparation_errors={}
calibrating=set()
preparation_attempted={}
feature_lock=threading.Lock()
shared_features=None
CALL_PROFILES=("vini","toretto","dasha","ghost")
PREPARE_PROFILES=tuple(dict.fromkeys(("toretto","vitya",*CALL_PROFILES,*store.PROFILES)))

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
            from infer.hubert import load_hubert_model,extract_hubert_features
            from cpu_features import optimize_hubert
            torch.set_num_threads(cpu_threads())
            shared_features=optimize_hubert(load_hubert_model(torch.device("cpu"),False),torch,extract_hubert_features)
            log.warning("VOICE_SHARED_FEATURES_READY elapsed_ms=%d",round((time.monotonic()-started)*1000))
        return shared_features

def active_streams(profile=None):
    candidates=[engines.get(profile)] if profile else list(engines.values())
    return any(current is not None and any(time.monotonic()-s["time"]<15 for s in list(current.streams.values())) for current in candidates)

def resident_budget(profile):
    """Avoid OOM at a real cgroup limit. File cache is reclaimable; anonymous RAM is not."""
    try:
        limit=Path("/sys/fs/cgroup/memory.max").read_text().strip()
        if limit=="max":return True
        stats=dict(line.split() for line in Path("/sys/fs/cgroup/memory.stat").read_text().splitlines())
        anon=int(stats["anon"])
        spec=store.spec(profile)
        estimate=2*spec["indexBytes"]+3*spec["modelBytes"]+160*1024**2
        return anon+estimate<int(limit)-128*1024**2
    except (OSError,ValueError,KeyError):return True

async def prepare_conference_assets():
    # Wake the actual engines, not just archive files. Give active conversion
    # priority and resume remaining work once speech stops.
    # Download the pinned archives concurrently with shared feature loading.
    # Bound storage concurrency: no duplicate downloads and no many-way CPU
    # contention; inference engine initialization remains serialized.
    file_slots=asyncio.Semaphore(2)
    async def prefetch(profile):
        async with file_slots:
            try:
                await asyncio.to_thread(prepare_files,profile)
                return True
            except Exception:
                preparation_errors[profile]="load"
                log.exception("VOICE_FILES_FAILED profile=%s",profile)
                return False
    pending={}
    if all(profile in engines for profile in PREPARE_PROFILES):
        await settle_pool()
        return
    for profile in PREPARE_PROFILES:
        if profile not in engines and time.monotonic()-preparation_attempted.get(profile,-1000)>=10:
            preparation_attempted[profile]=time.monotonic()
            pending[profile]=asyncio.create_task(prefetch(profile))
    try:
        await asyncio.to_thread(prepare_features)
        # Never idle an inference slot behind a slow archive. Choose the
        # highest-priority downloaded file, keep only one engine initializing
        # and keep the original memory and active-speech guards in force.
        remaining=dict(pending)
        while remaining:
            if not any(task.done() for task in remaining.values()):
                await asyncio.wait(remaining.values(),return_when=asyncio.FIRST_COMPLETED)
            profile=next(p for p,task in remaining.items() if task.done())
            files=remaining.pop(profile)
            try:
                if not await files:
                    continue
                # Give ongoing speech priority, while ensuring a long call
                # cannot permanently starve the remaining resident models.
                deadline=time.monotonic()+3
                while active_streams() and time.monotonic()<deadline:
                    await asyncio.sleep(.25)
                if not await ensure_engine(profile,background=True):
                    preparation_errors[profile]="memory"
                    log.warning("VOICE_POOL_MEMORY_GUARD profile=%s",profile)
                else:
                    preparation_errors.pop(profile,None)
            except Exception:
                preparation_errors[profile]="load"
                log.exception("VOICE_PREPARE_FAILED profile=%s",profile)
    except Exception:
        log.exception("VOICE_SHARED_FEATURES_FAILED")
    finally:
        if pending:
            await asyncio.gather(*pending.values(),return_exceptions=True)
    log.warning("VOICE_POOL_READY profiles=%s",",".join(sorted(engines)))
    if pending:await settle_pool()

async def settle_pool():
    # Defer the full search until all voices can serve. Resume an interrupted
    # pass on the next status poll. Never recalibrate a tuned engine on a poll.
    for profile in PREPARE_PROFILES:
        proc=engines.get(profile)
        if not isinstance(proc,Engine) or getattr(proc,"pool_tuned",False):continue
        if active_streams() or priority.live or requested_profiles:break
        async with locks[profile]:
            if engines.get(profile) is not proc or proc.streams:continue
            def yield_on_request():
                if priority.live or requested_profiles:
                    raise InterruptedError()
            try:
                proc.before_probe=yield_on_request
                await run_inference(proc.remeasure_idle)
                proc.pool_tuned=True
                log.warning("VOICE_IDLE_TUNED profile=%s block_ms=%d",profile,proc.live_block_ms)
            except InterruptedError:
                break
            except Exception:
                proc.pool_tuned=True
                log.exception("VOICE_IDLE_TUNE_SKIPPED profile=%s",profile)
            finally:
                proc.before_probe=None

async def prepare_conference_files():
    # Retained for file-only preparation tools: the actual room prewarmer
    # runs ensure_engine, which includes inference warmup.
    for profile in CALL_PROFILES:
        if active_streams():break
        try:await asyncio.to_thread(prepare_files,profile)
        except Exception:log.exception("Voice file prefetch failed profile=%s",profile)

def auth(request,profile=None):
    token=os.getenv("HOT_HAT_RVC_TOKEN","")
    if not token or not hmac.compare_digest(request.headers.get("authorization",""),"Bearer "+token):
        raise HTTPException(401,"Unauthorized")
    if profile is not None and profile not in store.PROFILES: raise HTTPException(404,"Unknown voice")

def warm_shared_engine(candidate):
    # Do the full-size conversion and a measured conversational block.
    # Never inherit another model's timing. The first conversion also
    # calibrates the process-wide thread budget and precision fallback.
    candidate.warmup(adaptive_blocks=False)
    full=candidate.latency_ms[800]
    block=400 if max(full)<=320 else 560
    try:
        timing=candidate.benchmark(block,3,"conversation")
    except Exception:
        log.exception("VOICE_SHORT_PROBE_SKIPPED frame_ms=%d",block)
        return
    candidate.latency_ms[block]=timing
    if sustainable(block,timing):
        candidate.live_block_ms=block
        candidate.legacy_short=block==400

def load(profile):
    global shared_features
    started=time.monotonic()
    priority.before_probe()
    model,index=store.prepare(profile,root/"models",prepared=prepare_files(profile))
    priority.before_probe()
    candidate=Engine(model,index,feature_model=prepare_features())
    candidate.before_probe=priority.before_probe
    calibrating.add(profile)
    try:
        warm_shared_engine(candidate)
    finally:
        calibrating.discard(profile)
    candidate.before_probe=None
    if candidate.rvc.model is not shared_features:
        # A failed quantized conversion falls back to the original feature
        # model. Subsequent profiles reuse that verified fallback.
        with feature_lock:shared_features=candidate.rvc.model
    log.warning("VOICE_ENGINE_READY profile=%s elapsed_ms=%d block_ms=%d",profile,round((time.monotonic()-started)*1000),candidate.live_block_ms)
    return candidate

async def ensure_engine(profile,background=False):
    global compute_slots
    if profile in engines:return engines[profile]
    # Verified file I/O is off the inference path and cannot hold model locks.
    await asyncio.to_thread(prepare_files,profile)
    async with model_init_lock:
        if profile in engines:return engines[profile]
        if not active_streams():await asyncio.to_thread(release_idle_allocations)
        if not resident_budget(profile):
            if background:return None
            # Never evict a live stream. Only low-memory fallback evicts a
            # genuinely idle model; the normal pool keeps every voice ready.
            for victim in sorted(engines,key=lambda p:last_used.get(p,0)):
                if locks[victim].locked() or active_streams(victim) or time.monotonic()-last_used.get(victim,0)<10:continue
                engines.pop(victim,None);last_used.pop(victim,None);gc.collect()
                if resident_budget(profile):break
            if not resident_budget(profile):raise HTTPException(503,"Voice pool memory busy")
        # model_init_lock serializes initializations. A different, published
        # model can keep serving live PCM while the next engine warms up.
        task=asyncio.create_task(asyncio.to_thread(load,profile))
        try:candidate=await asyncio.shield(task)
        except asyncio.CancelledError:
            try:await asyncio.shield(task)
            finally:raise
        if not engines:
            # No published model can be using the old limiter. After the
            # first calibrated engine, keep aggregate thread use within quota.
            compute_slots=asyncio.Semaphore(compute_concurrency())
        engines[profile]=candidate;last_used[profile]=time.monotonic()
        if not active_streams():await asyncio.to_thread(release_idle_allocations)
        asyncio.create_task(mark_profile_verified(profile))
        return candidate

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
    global conference_preparation
    if conference_preparation is None:conference_preparation=asyncio.create_task(prepare_conference_assets())

def profile_progress(profile):
    # Each milestone contributes one quarter. Engines must pass a live-block
    # inference probe before publication. An evicted engine loses that credit.
    if profile in engines:return 100
    if profile in calibrating:return 75
    if profile not in prepared_files:return 0
    return 50 if shared_features is not None else 25

@app.post("/prepare-conference")
async def prepare_conference(request:Request):
    global conference_preparation
    auth(request)
    if conference_preparation is None or conference_preparation.done():
        conference_preparation=asyncio.create_task(prepare_conference_assets())
    return {"accepted":True,"ready":sorted(engines),
            "progress":{p:profile_progress(p) for p in store.PROFILES},
            "errors":dict(preparation_errors),"preparing":not conference_preparation.done()}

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

async def mark_profile_verified(profile):
    if profile in verified_profiles:
        return
    verified_profiles.add(profile)
    try:
        if not await asyncio.to_thread(store.verified,profile):
            await asyncio.to_thread(store.mark_verified,profile)
    except Exception:
        verified_profiles.discard(profile)
        log.exception("VOICE_MARKER_FAILED profile=%s",profile)

@app.post("/{profile}/warmup")
async def warmup(profile:str,request:Request):
    auth(request,profile)
    try:
        engine=await ensure_engine(profile)
        last_used[profile]=time.monotonic()
        # The engine is published only after exact archive validation and
        # two successful real inference blocks. Storage marker maintenance
        # is not part of a live microphone activation.
        if profile not in verified_profiles:
            asyncio.create_task(mark_profile_verified(profile))
        log.warning("VOICE_READY profile=%s sha256=%s",profile,store.spec(profile)["sha256"])
        return {"ready":True,"profile":profile,"sha256":store.spec(profile)["sha256"],
                "block_ms":engine.negotiated_block_ms(request.headers.get("x-rvc-short-blocks")),"adaptive_blocks":True}
    except HTTPException: raise
    except Exception:
        log.exception("Voice initialization failed profile=%s",profile);raise HTTPException(503,"Model unavailable")

@app.post("/{profile}/close")
async def close(profile:str,request:Request):
    auth(request,profile);sid=request.headers.get("x-stream-id","")
    if not re.fullmatch("[0-9a-f]{32}",sid):raise HTTPException(400,"Invalid stream")
    async with locks[profile]:
        engine=engines.get(profile)
        if engine is not None:engine.streams.pop(sid,None)
    return {"closed":True}

@app.post("/{profile}/convert")
async def convert(profile:str,request:Request):
    auth(request,profile)
    try:
        rate=int(request.headers.get("x-sample-rate",""));seq=int(request.headers.get("x-sequence",""));sid=request.headers.get("x-stream-id","")
        expected=int(request.headers.get("content-length",""));ms=pcm_block_ms(rate,expected)
        if not re.fullmatch("[0-9a-f]{32}",sid) or not 0<=seq<1000000 or int(request.headers.get("content-length",""))!=expected:raise ValueError()
    except ValueError:raise HTTPException(400,"Invalid PCM")
    raw=bytearray()
    async for part in request.stream():
        raw.extend(part)
        if len(raw)>expected:raise HTTPException(413,"PCM too large")
    if len(raw)!=expected:raise HTTPException(400,"Wrong PCM size")
    # Keep two HTTP blocks in flight per client without changing PCM order.
    # The model lock is not held while an earlier sequence is still in transit.
    deadline=time.monotonic()+6
    lock=locks[profile]
    requested_profiles.add(profile)
    while True:
        try:await asyncio.wait_for(lock.acquire(),timeout=max(.01,deadline-time.monotonic()))
        except asyncio.TimeoutError:raise HTTPException(503,"Voice busy")
        finally:requested_profiles.discard(profile)
        engine=engines.get(profile)
        if engine is None:
            lock.release();raise HTTPException(503,"Warm up requested voice first")
        expected_seq=engine.streams.get(sid,{}).get("seq",0)
        if seq<=expected_seq:break
        lock.release()
        if time.monotonic()>=deadline:raise HTTPException(503,"Waiting for previous block")
        await asyncio.sleep(.015)
    try:
        with priority.live_block():
            started=time.monotonic()
            async with compute_slots:
                pcm=await run_inference(engine.process,sid,seq,rate,bytes(raw))
            elapsed=round((time.monotonic()-started)*1000)
        engine.observe_live_cost(ms,elapsed)
        last_used[profile]=time.monotonic()
        if elapsed>ms:log.warning("VOICE_BLOCK_SLOW profile=%s frame_ms=%d compute_ms=%d",profile,ms,elapsed)
        return Response(pcm,media_type="application/octet-stream",headers={"X-RVC-Compute-Ms":str(elapsed)})
    except ValueError:raise HTTPException(400,"Invalid stream sequence")
    except Exception:
        log.exception("Voice conversion failed profile=%s",profile);raise HTTPException(503,"Conversion failed")
    finally:lock.release()

if __name__=="__main__":
    import socket,uvicorn
    listener=socket.socket(socket.AF_INET6,socket.SOCK_STREAM)
    listener.setsockopt(socket.SOL_SOCKET,socket.SO_REUSEADDR,1);listener.setsockopt(socket.IPPROTO_IPV6,socket.IPV6_V6ONLY,0)
    listener.bind(("::",int(os.getenv("PORT","8080"))));listener.listen(128)
    uvicorn.Server(uvicorn.Config(app,access_log=False)).run(sockets=[listener])

