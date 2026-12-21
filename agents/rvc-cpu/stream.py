"""One shared CPU model, isolated short-lived per-stream pitch/audio state."""
import math
import hashlib
import os
import time
from collections import OrderedDict
from types import SimpleNamespace
from speech_cleanup import SpeechCleanup

BLOCK_MS=800
CONTEXT_MS=240
OVERLAP_MS=40
SEARCH_MS=10
DELAY_MS=OVERLAP_MS+SEARCH_MS
MAX_STREAMS=8
STREAM_TTL=30
RATES={16000,24000,32000,40000,48000}

def block_bytes(rate):
    if rate not in RATES:
        raise ValueError("Unsupported sample rate")
    return rate*BLOCK_MS//1000*2

class Engine:
    def __init__(self, model,index,feature_model=None):
        import numpy as np
        import torch
        import faiss
        from infer.cli import create_config
        from infer.rtrvc import RVC
        self.np,self.torch=np,torch
        torch.set_num_threads(max(4,min(8,int(os.getenv('RVC_CPU_THREADS','4')))))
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
        prior=None if feature_model is None else SimpleNamespace(model=feature_model,pth_path=None)
        self.rvc=RVC(0,0,str(model),str(index),0.75,cfg) if prior is None else RVC(0,0,str(model),str(index),0.75,cfg,last_rvc=prior)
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

    def warmup(self):
        np=self.np
        t=np.arange(self.block,dtype=np.float32)/16000
        raw=np.rint(np.sin(2*np.pi*220*t)*2000).astype("<i2").tobytes()
        key="internal-warmup"
        try:
            self.process(key,0,16000,raw)
            self.process(key,1,16000,raw)
        finally:
            self.streams.pop(key,None)

    def process(self,stream,seq,rate,data):
        from scipy.signal import resample_poly
        np,torch=self.np,self.torch
        if len(data)!=block_bytes(rate):
            raise ValueError("Wrong PCM block size")
        now=time.monotonic()
        for key in list(self.streams):
            if now-self.streams[key]["time"]>STREAM_TTL:
                del self.streams[key]
        state=self.streams.get(stream)
        digest=hashlib.sha256(data).digest()
        if (state is not None and state["rate"]==rate and seq in state.get("recent",{})
                and state["recent"][seq][0]==digest):
            state["time"]=now
            self.streams.move_to_end(stream)
            return state["recent"][seq][1]
        if seq==0:
            if stream not in self.streams and len(self.streams)>=MAX_STREAMS:
                # Lost/disconnected clients must not block all new utterances.
                self.streams.popitem(last=False)
            state=dict(buf=torch.zeros(self.block+self.context+self.overlap+self.search),
                pitch=torch.zeros_like(self.rvc.cache_pitch),pitchf=torch.zeros_like(self.rvc.cache_pitchf),
                tail=torch.zeros(self.fade),cleanup=SpeechCleanup(),seq=0,rate=rate,time=now,recent=OrderedDict())
            self.streams[stream]=state
        else:
            state=self.streams.get(stream)
        if state is None or state["seq"]!=seq or state["rate"]!=rate:
            raise ValueError("Invalid stream sequence")
        self.rvc.cache_pitch.copy_(state["pitch"])
        self.rvc.cache_pitchf.copy_(state["pitchf"])
        raw=np.frombuffer(data,dtype="<i2").astype(np.float32)/32768
        g=math.gcd(rate,16000)
        signal=resample_poly(raw,16000//g,rate//g).astype(np.float32)
        if len(signal)!=self.block:
            raise ValueError("Resampling changed block size")
        buf=state["buf"].clone()
        buf[:-self.block]=buf[self.block:].clone()
        buf[-self.block:]=torch.from_numpy(signal)
        with torch.inference_mode():
            audio=self.rvc.infer(buf,self.block,self.context//160,
                (self.block+self.overlap+self.search)//160,"pm").float().flatten()
        audio=audio.clone()
        if len(audio)<self.nout+self.fade or not torch.isfinite(audio).all():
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
        if len(audio)<self.nout+self.fade:
            raise RuntimeError("Invalid SOLA output length")
        audio[:self.fade]=audio[:self.fade]*self.window+previous*(1-self.window)
        g=math.gcd(40000,rate)
        reference=buf[self.context:self.context+self.block].cpu().numpy()
        cleaned=state["cleanup"].process(audio[:self.nout].cpu().numpy(),reference)
        output=resample_poly(cleaned,rate//g,40000//g)
        pcm=np.clip(np.rint(output*32768),-32768,32767).astype("<i2").tobytes()
        if len(pcm)!=len(data):
            raise RuntimeError("Invalid output length")
        state.update(buf=buf,pitch=self.rvc.cache_pitch.clone(),pitchf=self.rvc.cache_pitchf.clone(),
            tail=audio[self.nout:self.nout+self.fade].clone(),seq=seq+1,time=time.monotonic(),
            last_digest=digest,last_pcm=pcm)
        state["recent"][seq]=(digest,pcm)
        while len(state["recent"])>3:state["recent"].popitem(last=False)
        self.streams.move_to_end(stream)
        return pcm

