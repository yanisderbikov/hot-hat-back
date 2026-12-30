"""Private RVC HTTP worker. No audio files or audio logging."""
import asyncio
import hmac
import logging
import os
import re
import time
from pathlib import Path

from fastapi import FastAPI, HTTPException, Request, Response
import voices_store
PARODY_DIGEST = voices_store.spec("shirik")["sha256"]
import bogdan_store
PROFILE=os.getenv("RVC_MODEL_PROFILE","parody")
if PROFILE not in ("parody","bogdan"):
    raise RuntimeError("Unknown RVC profile")
from stream import run_inference, Engine, block_bytes, pcm_block_ms, BLOCK_MS, DELAY_MS

log=logging.getLogger("rvc")
app=FastAPI(docs_url=None,redoc_url=None,openapi_url=None)
lock=asyncio.Lock()
engine=None
# One cold start per process, independent of HTTP disconnects. Only the
# dedicated parody service accepts asynchronous status polls.
loading_task=None
loading_stage="starting"
retry_after=0.0
jwks_client=None
AUD="hot-hat-rvc-bootstrap"
ISS="https://token.actions.githubusercontent.com"
REPO="yanisderbikov/hot-hat"
WORKFLOW=REPO+"/.github/workflows/rvc-cpu-transfer.yml@refs/heads/new-dev"

def authenticate(request):
    token=os.getenv("HOT_HAT_RVC_TOKEN","")
    if not token or not hmac.compare_digest(request.headers.get("authorization",""),"Bearer "+token):
        raise HTTPException(401,"Unauthorized")

def bootstrap_auth(request):
    global jwks_client
    if PROFILE!="parody" or os.getenv("RVC_BOOTSTRAP_ENABLED","false").lower()!="true":
        raise HTTPException(404,"Not found")
    auth=request.headers.get("authorization","")
    if not auth.startswith("Bearer "):
        raise HTTPException(401,"Unauthorized")
    try:
        import jwt
        if jwks_client is None:
            jwks_client=jwt.PyJWKClient(ISS+"/.well-known/jwks",cache_keys=True,timeout=5)
        token=auth[7:]
        key=jwks_client.get_signing_key_from_jwt(token).key
        claims=jwt.decode(token,key,algorithms=["RS256"],audience=AUD,issuer=ISS,
            options={"require":["exp","iat","iss","aud","sub"]})
        if claims.get("repository")!=REPO or claims.get("repository_id")!="1340850940" or claims.get("ref")!="refs/heads/new-dev" or claims.get("workflow_ref")!=WORKFLOW or claims.get("repository_visibility")!="private":
            raise ValueError("Untrusted workflow")
    except Exception:
        raise HTTPException(401,"Unauthorized")

def get_engine():
    global engine,loading_stage
    if engine is None:
        loading_stage="files"
        root=Path(os.getenv("RVC_CACHE_DIR","/tmp/private-rvc"))
        if PROFILE=="bogdan":
            model,index=bogdan_store.prepare(root)
        else:
            model,index=voices_store.prepare("shirik",root/"cast")
        loading_stage="model"
        candidate=Engine(model,index)
        loading_stage="inference"
        candidate.warmup(adaptive_blocks=True)
        engine=candidate
        loading_stage="ready"
    return engine

# A Railway wake can coincide with CPU-heavy application startup. Recheck
# only sluggish profiles after load settles. Stop between probes on demand.
idle_check=None
audio_requested=False

async def check_idle_model(candidate):
    global audio_requested
    await asyncio.sleep(15)
    if candidate is not engine or candidate.streams or lock.locked():return
    async with lock:
        audio_requested=False
        def yield_on_live():
            if audio_requested:raise InterruptedError()
        candidate.before_probe=yield_on_live
        try:
            await run_inference(candidate.remeasure_idle)
            log.warning("RVC_IDLE_TUNED profile=%s block_ms=%d",PROFILE,candidate.live_block_ms)
        except InterruptedError:
            pass
        except Exception:
            log.exception("RVC_IDLE_TUNE_SKIPPED")
        finally:
            candidate.before_probe=None

def tune_when_idle():
    global idle_check
    if getattr(engine,"live_block_ms",0)>=560 and hasattr(engine,"remeasure_idle"):
        if idle_check is None or idle_check.done():
            idle_check=asyncio.create_task(check_idle_model(engine))

async def load_parody():
    global loading_stage,retry_after
    started=time.monotonic()
    try:
        async with lock:
            await run_inference(get_engine)
        tune_when_idle()
        log.warning("SHIRIK_MODEL_READY sha256=%s block_ms=%d seconds=%.1f",PARODY_DIGEST,getattr(engine,"live_block_ms",BLOCK_MS),time.monotonic()-started)
    except Exception as exc:
        loading_stage="retry"
        retry_after=time.monotonic()+5
        log.warning("Parody RVC initialization: %s",type(exc).__name__)

def start_parody():
    global loading_task
    if (PROFILE=="parody" and engine is None and time.monotonic()>=retry_after
            and (loading_task is None or loading_task.done())):
        loading_task=asyncio.create_task(load_parody())

@app.get("/health")
async def health():
    return {"status":"ok","device":"cpu"}

@app.post("/bootstrap/upload-url")
async def bootstrap(request:Request):
    await asyncio.to_thread(bootstrap_auth,request)
    # Provision through the checksum-pinned shared voice archive only.
    raise HTTPException(409,"Use the shared shirik archive")

@app.post("/bootstrap/verify")
async def verify(request:Request):
    await asyncio.to_thread(bootstrap_auth,request)
    if lock.locked():
        raise HTTPException(503,"Busy")
    async with lock:
        try:
            t=time.monotonic()
            await run_inference(get_engine)
            return {"ready":True,"device":"cpu","sha256":PARODY_DIGEST,"load_ms":round((time.monotonic()-t)*1000)}
        except Exception:
            log.exception("Model initialization failed")
            raise HTTPException(503,"Model unavailable")

from bogdan_upload import ArchiveUpload, CHUNK_BYTES
upload_lock=asyncio.Lock()
upload=ArchiveUpload(Path(os.getenv("RVC_CACHE_DIR","/tmp/private-rvc"))/"bogdan-upload"/"archive.part")

def require_bogdan(request):
    authenticate(request)
    if PROFILE!="bogdan":
        raise HTTPException(404,"Not found")

@app.post("/model/upload/status")
async def upload_status(request:Request):
    require_bogdan(request)
    async with upload_lock:
        return {"offset":upload.offset(),"chunkBytes":CHUNK_BYTES,"bytes":bogdan_store.ARCHIVE_BYTES}

@app.post("/model/upload/chunk")
async def upload_chunk(request:Request):
    require_bogdan(request)
    try:
        offset=int(request.query_params.get("offset",""))
        length=int(request.headers.get("content-length",""))
        if offset<0 or offset>=bogdan_store.ARCHIVE_BYTES or offset%CHUNK_BYTES or length!=min(CHUNK_BYTES,bogdan_store.ARCHIVE_BYTES-offset):
            raise ValueError()
    except ValueError:
        raise HTTPException(400,"Invalid chunk")
    raw=bytearray()
    async for part in request.stream():
        raw.extend(part)
        if len(raw)>length:
            raise HTTPException(413,"Chunk too large")
    if len(raw)!=length:
        raise HTTPException(400,"Incomplete chunk")
    async with upload_lock:
        try:
            result=await asyncio.to_thread(upload.append,offset,bytes(raw))
            return {"offset":result}
        except ValueError:
            raise HTTPException(409,"Upload offset or chunk mismatch")

@app.post("/model/upload/finish")
async def upload_finish(request:Request):
    require_bogdan(request)
    async with upload_lock:
        if upload.offset()!=bogdan_store.ARCHIVE_BYTES:
            # Retry after a lost final response, but only for the exact stored object.
            try:
                meta=await asyncio.to_thread(bogdan_store.s3().head_object,
                    Bucket=os.environ["HOT_HAT_S3_BUCKET"],Key=bogdan_store.KEY)
                if meta.get("ContentLength")==bogdan_store.ARCHIVE_BYTES:
                    return {"stored":True,"sha256":bogdan_store.DIGEST,"bytes":bogdan_store.ARCHIVE_BYTES}
            except Exception:
                pass
            raise HTTPException(409,"Incomplete archive")
        try:
            result=await asyncio.to_thread(bogdan_store.store_archive,upload.path)
            upload.reset()
            log.warning("BOGDAN_ARCHIVE_STORED sha256=%s",bogdan_store.DIGEST)
            return result
        except ValueError:
            upload.reset()
            raise HTTPException(400,"Archive digest mismatch")
        except Exception:
            log.exception("Bogdan storage unavailable")
            raise HTTPException(503,"Storage unavailable")

def warmup_result(ready):
    result={"ready":bool(ready),"device":"cpu"}
    if PROFILE=="bogdan":
        result.update(profile="bogdan",sha256=bogdan_store.DIGEST if ready else None)
    else:
        result.update(profile="parody",sha256=PARODY_DIGEST if ready else None)
    return result

def negotiated(proc,request):
    if proc is None or request.headers.get("x-rvc-short-blocks") is None:
        return BLOCK_MS
    return proc.negotiated_block_ms(request.headers.get("x-rvc-short-blocks"))

@app.on_event("startup")
async def check_bogdan_archive():
    # Inspect only the dedicated private object. Never log storage credentials.
    if PROFILE=="parody":
        # Start on wake, not after several failed agent handshakes. Keep the
        # bootstrap-only container usable before the archive has been uploaded.
        if os.getenv("HOT_HAT_RVC_TOKEN") and os.getenv("HOT_HAT_S3_BUCKET"):
            start_parody()
        return
    async def verify():
        try:
            # get_engine verifies the exact archive bytes/hash and entries itself;
            # a second S3 HEAD round-trip only delays cold starts.
            started=time.monotonic()
            async with lock:
                await run_inference(get_engine)
            tune_when_idle()
            log.warning("BOGDAN_MODEL_READY sha256=%s elapsed_ms=%d block_ms=%d",bogdan_store.DIGEST,round((time.monotonic()-started)*1000),engine.live_block_ms)
        except Exception as error:
            code=getattr(error,"response",{}).get("Error",{}).get("Code","")
            log.warning("BOGDAN_MODEL_STATUS %s",
                        "ARCHIVE_MISSING" if code in ("404","NoSuchKey","NotFound") else "NOT_READY")
    asyncio.create_task(verify())

@app.post("/warmup")
async def warmup(request:Request):
    authenticate(request)
    # Conference status polls share the startup job. Normal warmups still
    # block until inference succeeds. If startup failed we retry under lock.
    if PROFILE=="bogdan" and request.headers.get("x-rvc-wait")=="0" and engine is None and lock.locked():
        return {**warmup_result(False),"loading":True,"stage":loading_stage}
    if PROFILE=="parody" and request.headers.get("x-rvc-wait")=="0" and engine is None:
        start_parody()
        return {**warmup_result(False),"loading":True,"stage":loading_stage}
    if engine is not None:
        return {**warmup_result(True),"block_ms":negotiated(engine,request),"adaptive_blocks":True}
    async with lock:
        try:
            proc=await run_inference(get_engine)
            return {**warmup_result(proc is not None),"block_ms":negotiated(proc,request),"adaptive_blocks":True}
        except Exception:
            log.exception("Model initialization failed")
            raise HTTPException(503,"Model unavailable")

@app.get("/ready")
async def ready(request:Request):
    authenticate(request)
    return {"ready":engine is not None,"block_ms":BLOCK_MS,"delay_ms":DELAY_MS}

@app.post("/stream/close")
async def close_stream(request:Request):
    authenticate(request)
    stream=request.headers.get("x-stream-id","")
    if not re.fullmatch(r"[0-9a-f]{32}",stream):
        raise HTTPException(400,"Invalid stream")
    async with lock:
        if engine is not None:
            engine.streams.pop(stream,None)
    return {"closed":True}

@app.post("/convert")
async def convert(request:Request):
    authenticate(request)
    return await convert_block(request)

@app.post("/bootstrap/convert")
async def bootstrap_convert(request:Request):
    await asyncio.to_thread(bootstrap_auth,request)
    return await convert_block(request)

async def convert_block(request:Request):
    global audio_requested
    try:
        rate=int(request.headers.get("x-sample-rate",""))
        seq=int(request.headers.get("x-sequence",""))
        stream=request.headers.get("x-stream-id","")
        expected=int(request.headers.get("content-length",""));ms=pcm_block_ms(rate,expected)
        if not re.fullmatch(r"[0-9a-f]{32}",stream) or not 0<=seq<1000000:
            raise ValueError()
        if int(request.headers.get("content-length",""))!=expected:
            raise ValueError()
    except ValueError:
        raise HTTPException(400,"Invalid PCM request")
    raw=bytearray()
    async for chunk in request.stream():
        raw.extend(chunk)
        if len(raw)>expected:
            raise HTTPException(413,"Block too large")
    if len(raw)!=expected:
        raise HTTPException(400,"Wrong block size")
    # Two browser requests may be in flight across the WAN. Preserve RVC
    # stream order even when HTTP requests reach this worker out of order.
    audio_requested=True
    deadline=time.monotonic()+6
    while True:
        try:
            await asyncio.wait_for(lock.acquire(),timeout=max(.01,deadline-time.monotonic()))
        except asyncio.TimeoutError:
            raise HTTPException(503,"Busy")
        state=engine.streams.get(stream) if engine is not None else None
        expected_seq=state["seq"] if state is not None else 0
        if seq<=expected_seq:
            break
        lock.release()
        if time.monotonic()>=deadline:
            raise HTTPException(503,"Waiting for previous block")
        await asyncio.sleep(.02)
    try:
        try:
            proc=engine or await run_inference(get_engine)
            started=time.monotonic()
            pcm=await run_inference(proc.process,stream,seq,rate,bytes(raw))
            elapsed=round((time.monotonic()-started)*1000)
            proc.observe_live_cost(ms,elapsed)
            if elapsed>ms:log.warning("RVC_BLOCK_SLOW profile=%s frame_ms=%d compute_ms=%d",PROFILE,ms,elapsed)
            return Response(pcm,media_type="application/octet-stream",headers={"X-RVC-Compute-Ms":str(elapsed)})
        except ValueError:
            raise HTTPException(400,"Invalid stream")
        except Exception:
            log.exception("RVC conversion failed")
            raise HTTPException(503,"RVC unavailable")
    finally:
        lock.release()

if __name__=="__main__":
    import uvicorn
    # Explicit dual-stack socket: Railway's healthcheck/edge and private IPv6 clients.
    import socket
    listener=socket.socket(socket.AF_INET6,socket.SOCK_STREAM)
    listener.setsockopt(socket.SOL_SOCKET,socket.SO_REUSEADDR,1)
    listener.setsockopt(socket.IPPROTO_IPV6,socket.IPV6_V6ONLY,0)
    listener.bind(("::",int(os.getenv("PORT","8080"))))
    listener.listen(128)
    uvicorn.Server(uvicorn.Config(app,access_log=False)).run(sockets=[listener])

