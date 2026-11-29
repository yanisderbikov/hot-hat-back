"""Immers RTX 4090: private outbound-only queue consumer for neuro replacement.

Only matting happens here: NEVER GenAPI, lip sync, voice changes or player GPU.
Input is already a completed Wan MP4 with the synthesized voice attached.
"""
import os
import re
import signal
import subprocess
import threading
import time
from pathlib import Path
from urllib.parse import urlparse

import requests

from app.matting import MattingError, process
from app.inspect_alpha import inspect

BASE=os.getenv("HOT_HAT_GPU_SERVER_BASE_URL","https://hot-hat-back.up.railway.app").rstrip("/")
TOKEN=os.getenv("HOT_HAT_GPU_TOKEN","")
PATH=BASE+"/api/v2/gpu/neuro"
STOP=False
HEALTH_FILE=Path("/tmp/hot-hat-gpu-queue.last-ok")

def stop(*_):
    global STOP
    STOP=True

signal.signal(signal.SIGTERM,stop)
signal.signal(signal.SIGINT,stop)

def make_client():
    parsed=urlparse(BASE)
    if parsed.scheme!="https" or not parsed.hostname or parsed.username or parsed.password:
        raise RuntimeError("GPU_SERVER_BASE_URL_MUST_BE_HTTPS")
    if len(TOKEN)<32:
        raise RuntimeError("GPU_MACHINE_TOKEN_NOT_CONFIGURED")
    s=requests.Session()
    s.headers.update({"X-Hot-Hat-Gpu-Token":TOKEN,
                      "X-Hot-Hat-Gpu-Worker-Version":"scrum-69"})
    return s

def heartbeat_while_working(job,finished,progress=None):
    # Dedicated session: requests.Session is not thread-safe. Preserve the same
    # private machine auth as /next; never print the bearer token.
    client=make_client()
    try:
        while not finished.wait(20):
            try:
                counter=progress or {}
                args={"frames":counter.get("frames",0),
                      "total":counter.get("total",0)}
                r=client.post(PATH+"/jobs/"+job+"/heartbeat",
                              params=args,timeout=(10,15))
                if r.status_code==409:
                    print("GPU matte heartbeat: claim no longer active job="+job,
                          flush=True)
                    return
                r.raise_for_status()
            except requests.RequestException as exc:
                # Machine network may have a transient error, but failed heartbeats
                # are visible in Docker logs and the backend's 10-minute lease still
                # protects against permanent dead workers.
                print("GPU matte heartbeat error "+type(exc).__name__+
                      " job="+job,flush=True)
    finally:
        client.close()

def handle(s,job):
    if not re.fullmatch(r"[0-9a-f-]{36}",job):
        raise RuntimeError("INVALID_GPU_JOB_ID")
    folder=Path("/clips")
    folder.mkdir(mode=0o700,parents=True,exist_ok=True)
    source=folder/(job+".mp4")
    alpha=folder/(job+"-alpha.webm")
    preview=folder/(job+"-preview.png")
    finished=threading.Event()
    progress={"frames":0,"total":0}
    heartbeat=None
    try:
        for p in (source,alpha,preview):p.unlink(missing_ok=True)
        with s.get(PATH+"/jobs/"+job+"/input",stream=True,timeout=(20,120)) as response:
            response.raise_for_status()
            count=0
            with source.open("xb") as out:
                os.chmod(source,0o600)
                for chunk in response.iter_content(chunk_size=262144):
                    count+=len(chunk)
                    if count>40*1024*1024:raise RuntimeError("GPU_INPUT_TOO_LARGE")
                    out.write(chunk)
        started=time.monotonic()
        print("GPU matte START job="+job+" source_bytes="+str(source.stat().st_size),flush=True)
        heartbeat=threading.Thread(target=heartbeat_while_working,
                args=(job,finished,progress),daemon=True)
        heartbeat.start()
        result=process(source,alpha,Path("/models"),
                       on_progress=lambda f,total: progress.update(
                           frames=f,total=total))
        audit=inspect(alpha,preview)
        with alpha.open("rb") as f:
            ack=s.post(PATH+"/jobs/"+job+"/result",
                       files={"video":(job+".webm",f,"video/webm")},
                       timeout=(20,180))
        ack.raise_for_status()
        print("completed job="+job+" frames="+str(result["frames"])+
              " transparent_pct="+str(audit["transparent_pct"])+
              " seconds="+str(round(time.monotonic()-started,2)),flush=True)
    finally:
        finished.set()
        if heartbeat is not None:
            heartbeat.join(timeout=3)
        for p in (source,alpha,preview):p.unlink(missing_ok=True)

def report_failure(s,job,error):
    # Report only an upper-case diagnostic code. Never send auth, local clips,
    # stack traces, private MP4 bytes or provider URLs to public logs.
    code=re.sub(r"[^A-Z0-9]+","_",(
        type(error).__name__+"_"+str(error)).upper()).strip("_")[:64]
    if len(code)<5:code="GPU_MATTE_UNKNOWN"
    try:
        response=s.post(PATH+"/jobs/"+job+"/failure",json={"code":code},
                        timeout=(15,35))
        response.raise_for_status()
        print("GPU matte FAILED job="+job+" code="+code+
              " status_reported_to_Railway",flush=True)
    except requests.RequestException as callback_error:
        print("GPU failure callback unavailable: "+
              type(callback_error).__name__,flush=True)

def main():
    s=make_client()
    print("Immers GPU queue running: outbound HTTPS, server-only neuro matting",flush=True)
    HEALTH_FILE.unlink(missing_ok=True)
    connected_once=False
    while not STOP:
        try:
            response=s.get(PATH+"/next",timeout=(15,35))
            response.raise_for_status()
            payload=response.json()
            if not isinstance(payload,dict) or not isinstance(payload.get("available"),bool):
                raise ValueError("GPU_QUEUE_BAD_RAILWAY_RESPONSE")
            # The queue has no HTTP /health endpoint. Record a real successful
            # machine-authenticated poll for Docker readiness monitoring.
            HEALTH_FILE.touch()
            if not connected_once:
                print("GPU queue CONNECTED to Railway: HTTP 200 /next, authentication OK",
                      flush=True)
                connected_once=True
            if payload.get("available"):
                job=str(payload["jobId"])
                try:
                    handle(s,job)
                except (requests.RequestException,OSError,RuntimeError,MattingError,ValueError,
                        BrokenPipeError,subprocess.SubprocessError) as error:
                    print("GPU matte exception "+type(error).__name__+
                          " job="+job+" reason="+str(error)[:220],flush=True)
                    report_failure(s,job,error)
                continue
        except requests.HTTPError as exc:
            code=exc.response.status_code if exc.response is not None else "unknown"
            print("GPU queue HTTP "+str(code)+"; verify shared Railway token",flush=True)
        except (requests.RequestException,OSError,RuntimeError,MattingError,ValueError) as exc:
            print("GPU queue error "+type(exc).__name__+": "+str(exc)[:140],flush=True)
        for _ in range(10):
            if STOP:break
            time.sleep(1)

if __name__=="__main__":
    main()
