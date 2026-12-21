"""One shared CPU model, isolated short-lived per-stream pitch/audio state."""
import math
import hashlib
import os
import time
import logging
import threading
from pathlib import Path
from collections import OrderedDict
from types import SimpleNamespace
from speech_cleanup import SpeechCleanup

BLOCK_MS=800
SHORT_BLOCK_MS=400
# A fixed allow-list preserves bounded PCM and exact 10 ms pitch frames.
BLOCK_SIZES={80,100,160,200,320,400,800}
log=logging.getLogger("rvc.latency")
_cpu_lock=threading.Lock()
_tuned_threads=None

def cpu_quota():
    try:
        quota,period=Path("/sys/fs/cgroup/cpu.max").read_text().split()
        if quota!="max":
            return max(1,int(quota)//int(period))
    except (OSError,ValueError):
        pass
    try:return max(1,len(os.sched_getaffinity(0)))
    except AttributeError:return max(1,os.cpu_count() or 1)

def thread_ceiling():
    return max(1,min(cpu_quota(),8,int(os.getenv("RVC_CPU_THREADS","4"))))

def cpu_threads():
    return _tuned_threads or thread_ceiling()

def compute_concurrency():
    return max(1,min(3,cpu_quota()//cpu_threads()))

def sustainable(ms,timings):
    # Keep headroom for the HTTP hop, scheduling and concurrent live audio.
    return bool(timings) and max(timings)<=min(ms*.80,ms-20)

def pick_threads(measured):
    # Prefer fewer CPU threads when the measured steady latency is close.
    # This permits several independent speakers without multiplying vCPU use.
    best=min(measured.values())
    return min(n for n,t in measured.items() if t<=best*1.10)

def negotiated_block_ms(capability,live_ms,legacy_short):
    if capability=="2":return live_ms
    if capability=="1" and legacy_short:return SHORT_BLOCK_MS
    return BLOCK_MS
CONTEXT_MS=240
OVERLAP_MS=40
SEARCH_MS=10
DELAY_MS=OVERLAP_MS+SEARCH_MS
MAX_STREAMS=8
STREAM_TTL=30
RATES={16000,24000,32000,40000,48000}

def block_bytes(rate,block_ms=BLOCK_MS):
    if rate not in RATES or block_ms not in BLOCK_SIZES:
        raise ValueError("Unsupported PCM format")
    return rate*block_ms//1000*2

def pcm_block_ms(rate,size):
    for ms in BLOCK_SIZES:
        if block_bytes(rate,ms)==size:
            return ms
    raise ValueError("Wrong PCM block size")

class Engine:
    def __init__(self, model,index,feature_model=None):
        import numpy as np
        import torch
        import faiss
        from infer.cli import create_config
        from infer.rtrvc import RVC
        self.np,self.torch=np,torch
        torch.set_num_threads(cpu_threads())
        try:
            torch.set_num_interop_threads(1)
        except RuntimeError:
            pass
        faiss.omp_set_num_threads(1)
        cfg=create_config()
        if torch.cuda.is_available() or str(cfg.device)!="cpu" or cfg.is_half:
            raise RuntimeError("CPU-only requirement violated")
        # Pinned RVC upstream supports last_rvc for reusing the identical
        # CPU FP32 HuBERT instance. A deliberately different path forces
        # new synthesizer and retrieval index for each exact voice.
        if feature_model is None:
            from infer.hubert import load_hubert_model,extract_hubert_features
            from cpu_features import optimize_hubert
            feature_model=optimize_hubert(load_hubert_model(torch.device("cpu"),False),torch,extract_hubert_features)
        prior=SimpleNamespace(model=feature_model,pth_path=None)
        self.rvc=RVC(0,0,str(model),str(index),0.75,cfg,last_rvc=prior)
        # Some IVF lists contain fewer than the requested eight neighbours
        # (upstream silently skipped retrieval altogether). Probe more lists.
        retrieval=getattr(self.rvc,"index",None)
        if retrieval is not None and hasattr(retrieval,"nprobe") and hasattr(retrieval,"nlist"):
            retrieval.nprobe=min(retrieval.nlist,max(8,retrieval.nprobe))
        if self.rvc.net_g is None or self.rvc.tgt_sr!=40000:
            raise RuntimeError("RVC model failed to load")
        self.streams=OrderedDict()
        self.block=BLOCK_MS*16
        self.context=CONTEXT_MS*16
        self.overlap=OVERLAP_MS*16
        self.search=SEARCH_MS*16
        self.fade=OVERLAP_MS*40
        self.nout=BLOCK_MS*40
        self.window=torch.sin(torch.linspace(0,math.pi/2,self.fade))**2
        self.live_block_ms=BLOCK_MS
        self.legacy_short=False
        self.latency_ms={}

    def benchmark(self,ms,count=3,tag="probe"):
        # Use deterministic, modulated harmonics (not users' microphones).
        # Discard the first inference at each shape; report the steady max.
        np=self.np
        t=np.arange(ms*16,dtype=np.float32)/16000
        raw=np.rint((np.sin(2*np.pi*137*t)+.35*np.sin(2*np.pi*274*t))*
                    (1800+600*np.sin(2*np.pi*9*t))).astype("<i2").tobytes()
        key="internal-"+tag
        timings=[]
        try:
            for seq in range(count):
                started=time.monotonic()
                self.process(key,seq,16000,raw)
                timings.append(round((time.monotonic()-started)*1000,1))
        finally:
            self.streams.pop(key,None)
        return timings[1:]

    def warmup(self):
        try:
            self._warmup()
        except Exception:
            if not getattr(self.rvc.model,"_hot_hat_int8",False):raise
            # Even a good feature-only probe must not break actual conversion.
            # Retry once using the original unmodified FP32 encoder.
            from infer.hubert import load_hubert_model
            log.exception("RVC_HUBERT_INT8_CONVERSION_FALLBACK")
            self.rvc.model=load_hubert_model(self.torch.device("cpu"),False)
            self.latency_ms.clear()
            self._warmup()

    def _warmup(self):
        global _tuned_threads
        # The first engine owns this startup tuning. No live model has been
        # published yet; never change global torch threading mid-conversation.
        with _cpu_lock:
            if _tuned_threads is None:
                ceiling=thread_ceiling()
                self.benchmark(BLOCK_MS,2,"initial")
                measured={}
                for threads in sorted({1,min(2,ceiling),ceiling},reverse=True):
                    self.torch.set_num_threads(threads)
                    try:measured[threads]=max(self.benchmark(400,3,"threads"))
                    except Exception:
                        log.exception("RVC_THREAD_PROBE_FAILED threads=%d",threads)
                _tuned_threads=pick_threads(measured) if measured else ceiling
                self.torch.set_num_threads(_tuned_threads)
                log.warning("RVC_CPU_TUNED threads=%d quota=%d probe_ms=%s",_tuned_threads,cpu_quota(),measured)
        self.torch.set_num_threads(cpu_threads())
        self.live_block_ms=BLOCK_MS
        self.legacy_short=False
        # Always benchmark baseline and shorter candidates with the same
        # context, pitch extractor, retrieval index and exact model weights.
        # Stop testing finer frames if both intermediate candidates miss
        # their budgets: fixed context/inference overhead cannot be hidden.
        for ms in (800,400,320,200,160,100,80):
            if ms<=160 and not sustainable(200,self.latency_ms.get(200,[])):
                break
            if ms<=100 and not sustainable(160,self.latency_ms.get(160,[])):
                break
            try:
                timing=self.benchmark(ms,3,"shape")
                self.latency_ms[ms]=timing
                qualifies=sustainable(ms,timing)
                if ms==400:self.legacy_short=qualifies
                if qualifies:self.live_block_ms=ms
                log.warning("RVC_LATENCY_PROBE frame_ms=%d steady_ms=%s sustainable=%s threads=%d",ms,timing,qualifies,cpu_threads())
            except Exception:
                if ms==800:raise
                log.exception("RVC_LATENCY_PROBE_FAILED frame_ms=%d",ms)
        log.warning("RVC_LATENCY_SELECTED frame_ms=%d steady_ms=%s",self.live_block_ms,self.latency_ms.get(self.live_block_ms,[]))

    def negotiated_block_ms(self,capability):
        return negotiated_block_ms(capability,self.live_block_ms,self.legacy_short)

    def process(self,stream,seq,rate,data):
        from scipy.signal import resample_poly
        np,torch=self.np,self.torch
        if _tuned_threads is not None and torch.get_num_threads()!=_tuned_threads:
            torch.set_num_threads(_tuned_threads)
        block_ms=pcm_block_ms(rate,len(data))
        block=block_ms*16
        nout=block_ms*40
        now=time.monotonic()
        for key in list(self.streams):
            if now-self.streams[key]["time"]>STREAM_TTL:
                del self.streams[key]
        state=self.streams.get(stream)
        digest=hashlib.sha256(data).digest()
        if (state is not None and state["rate"]==rate and state["block_ms"]==block_ms and seq in state.get("recent",{})
                and state["recent"][seq][0]==digest):
            state["time"]=now
            self.streams.move_to_end(stream)
            return state["recent"][seq][1]
        if seq==0:
            if stream not in self.streams and len(self.streams)>=MAX_STREAMS:
                # Lost/disconnected clients must not block all new utterances.
                self.streams.popitem(last=False)
            state=dict(buf=torch.zeros(block+self.context+self.overlap+self.search),
                pitch=torch.zeros_like(self.rvc.cache_pitch),pitchf=torch.zeros_like(self.rvc.cache_pitchf),
                tail=torch.zeros(self.fade),cleanup=SpeechCleanup(),seq=0,rate=rate,block_ms=block_ms,time=now,recent=OrderedDict())
            self.streams[stream]=state
        else:
            state=self.streams.get(stream)
        if state is None or state["seq"]!=seq or state["rate"]!=rate or state["block_ms"]!=block_ms:
            raise ValueError("Invalid stream sequence")
        self.rvc.cache_pitch.copy_(state["pitch"])
        self.rvc.cache_pitchf.copy_(state["pitchf"])
        raw=np.frombuffer(data,dtype="<i2").astype(np.float32)/32768
        g=math.gcd(rate,16000)
        signal=resample_poly(raw,16000//g,rate//g).astype(np.float32)
        if len(signal)!=block:
            raise ValueError("Resampling changed block size")
        buf=state["buf"].clone()
        buf[:-block]=buf[block:].clone()
        buf[-block:]=torch.from_numpy(signal)
        # A digitally silent block with fully silent history needs no neural
        # inference. Keep all stream clocks/sequence and pitch state moving.
        # Do not threshold quiet speech: only exact PCM zeros qualify.
        if not torch.count_nonzero(buf).item():
            pcm=bytes(len(data))
            state.update(buf=buf,pitch=torch.zeros_like(state["pitch"]),
                pitchf=torch.zeros_like(state["pitchf"]),tail=torch.zeros_like(state["tail"]),
                cleanup=SpeechCleanup(),seq=seq+1,time=time.monotonic(),last_digest=digest,last_pcm=pcm)
            state["recent"][seq]=(digest,pcm)
            while len(state["recent"])>3:state["recent"].popitem(last=False)
            self.streams.move_to_end(stream)
            return pcm
        with torch.inference_mode():
            audio=self.rvc.infer(buf,block,self.context//160,
                (block+self.overlap+self.search)//160,"pm").float().flatten()
        audio=audio.clone()
        if len(audio)<nout+self.fade or not torch.isfinite(audio).all():
            raise RuntimeError("Invalid RVC output")
        # Align the overlap to the previous synthesized tail within the
        # existing 10 ms search budget (SOLA), rather than mixing misaligned pitches.
        previous=state["tail"]
        offset=0
        if seq>0 and torch.linalg.vector_norm(previous)>0.01:
            search=self.search*40000//16000
            candidate=audio[:self.fade+search].unfold(0,self.fade,1)
            corr=(candidate@previous)/(torch.linalg.vector_norm(candidate,dim=1)*torch.linalg.vector_norm(previous)+1e-8)
            if torch.isfinite(corr).all():
                offset=int(torch.argmax(corr).item())
        audio=audio[offset:].clone()
        if len(audio)<nout+self.fade:
            raise RuntimeError("Invalid SOLA output length")
        audio[:self.fade]=audio[:self.fade]*self.window+previous*(1-self.window)
        g=math.gcd(40000,rate)
        reference=buf[self.context:self.context+block].cpu().numpy()
        cleaned=state["cleanup"].process(audio[:nout].cpu().numpy(),reference)
        output=resample_poly(cleaned,rate//g,40000//g)
        pcm=np.clip(np.rint(output*32768),-32768,32767).astype("<i2").tobytes()
        if len(pcm)!=len(data):
            raise RuntimeError("Invalid output length")
        state.update(buf=buf,pitch=self.rvc.cache_pitch.clone(),pitchf=self.rvc.cache_pitchf.clone(),
            tail=audio[nout:nout+self.fade].clone(),seq=seq+1,time=time.monotonic(),
            last_digest=digest,last_pcm=pcm)
        state["recent"][seq]=(digest,pcm)
        while len(state["recent"])>3:state["recent"].popitem(last=False)
        self.streams.move_to_end(stream)
        return pcm

