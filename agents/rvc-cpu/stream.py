"""One shared CPU model, isolated short-lived per-stream pitch/audio state."""
import math
import asyncio
from concurrent.futures import ThreadPoolExecutor
import hashlib
import os
# PyTorch and FAISS share the process quota. Never spin an idle OpenMP
# team on the vCPUs needed by the next PCM block.
os.environ.setdefault("OMP_WAIT_POLICY","PASSIVE")
os.environ["KMP_BLOCKTIME"]="0"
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
BLOCK_SIZES={80,100,160,200,320,400,480,560,640,800}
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

# Keep thread-local OpenMP settings and warmed convolution kernels on
# live calls. File downloads and other asyncio workers do not enter this pool.
_inference_pool=ThreadPoolExecutor(max_workers=min(3,cpu_quota()),thread_name_prefix="voice-pcm")
async def run_inference(fn,*args):
    future=asyncio.get_running_loop().run_in_executor(_inference_pool,fn,*args)
    try:
        return await asyncio.shield(future)
    except asyncio.CancelledError:
        # Do not release a per-model lock while native code still mutates pitch.
        try:await asyncio.shield(future)
        finally:raise

def gated_silence(peak,gain,hold):
    # SpeechCleanup can only open above -54 dB RMS. Even the maximum
    # sample of the whole context must be below -60 dB, with no tail.
    return peak<.001 and gain<.00001 and hold==0

def sustainable(ms,timings):
    # Keep headroom for the HTTP hop, scheduling and concurrent live audio.
    return bool(timings) and max(timings)<=min(ms*.80,ms-20)

def tune_for_realtime(measured):
    # During cold start a single 800ms probe can make two threads look
    # faster even when short frames are slower and neither passes. Keep
    # the full quota for one voice instead of scheduling two slow copies.
    if not any(sustainable(800,[full]) for full,_ in measured.values()):
        return max(measured)
    return pick_threads(measured)

def pick_threads(measured):
    # Choose against measured real-time throughput at both short and full
    # frames. A slightly faster short probe must not select a configuration
    # that cannot sustain a complete 800ms speech block.
    short=[n for n,(full,small) in measured.items()
           if sustainable(800,[full]) and sustainable(400,[small])]
    full=[n for n,(full,small) in measured.items() if sustainable(800,[full])]
    candidates=short or full or list(measured)
    axis=1 if short else 0
    best=min(measured[n][axis] for n in candidates)
    return min(n for n in candidates if measured[n][axis]<=best*1.03)

def negotiated_block_ms(capability,live_ms,legacy_short):
    if capability=="3":return live_ms
    if capability=="2":return live_ms if live_ms in (80,100,160,200,320,400,800) else BLOCK_MS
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
        from index_vectors import compact_retrieval
        compact_retrieval(self.rvc,faiss,np)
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

    def benchmark(self,ms,count=3,tag="probe",outputs=None):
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
                before_probe=getattr(self,"before_probe",None)
                if before_probe:before_probe()
                started=time.monotonic()
                pcm=self.process(key,seq,16000,raw)
                if outputs is not None and seq>0:outputs.append(pcm)
                timings.append(round((time.monotonic()-started)*1000,1))
        finally:
            self.streams.pop(key,None)
        return timings[1:]

    def warmup(self,*,adaptive_blocks=True):
        from cpu_features import restore_hubert
        try:
            self._warmup(adaptive_blocks)
        except Exception:
            if not restore_hubert(self.rvc.model):raise
            log.exception("RVC_HUBERT_BF16_CONVERSION_FALLBACK")
            self.latency_ms.clear()
            self._warmup(adaptive_blocks)

    def probe_synth_precision(self):
        from cpu_features import bf16_supported,audio_similarity,synth_qualifies
        self.fp32_infer=None
        if getattr(self,"before_probe",None) is not None:
            # The shared pool stays at full precision. Benchmarking two
            # precision modes on every profile stalls unrelated voices.
            return
        if not bf16_supported():return
        original=self.rvc.net_g.infer
        torch=self.torch
        def fast(*args,**kwargs):
            with torch.autocast(device_type="cpu",dtype=torch.bfloat16):
                return original(*args,**kwargs)
        keep=False
        try:
            reference=[];candidate=[]
            # Compare the same stochastic excitation on the first, private
            # engine only. Never reset global random state during live speech.
            def trial(tag,out):
                if _tuned_threads is not None:return max(self.benchmark(400,3,tag,out))
                with torch.random.fork_rng(devices=[]):
                    return max(self.benchmark(400,3,tag,out))
            baseline=trial("fp32-synth",reference)
            self.rvc.net_g.infer=fast
            accelerated=trial("bf16-synth",candidate)
            pairs=[audio_similarity(self.np,a,b) for a,b in zip(reference,candidate)]
            keep=synth_qualifies(baseline,accelerated,pairs)
            log.warning("RVC_SYNTH_BF16_%s base_ms=%.1f fast_ms=%.1f quality=%s",
                "SELECTED" if keep else "REJECTED",baseline,accelerated,pairs)
        except Exception:
            log.exception("RVC_SYNTH_BF16_UNAVAILABLE")
        finally:
            if not keep:self.rvc.net_g.infer=original
        self.fp32_infer=original if keep else None

    def _warmup(self,adaptive_blocks):
        global _tuned_threads
        fixed_timing=None
        # The first engine owns this startup tuning. No live model has been
        # published yet; never change global torch threading mid-conversation.
        with _cpu_lock:
            if _tuned_threads is None:
                ceiling=thread_ceiling()
                # FAISS can share libgomp with PyTorch and reset its thread
                # count during index setup. Probe the same budget used live.
                self.torch.set_num_threads(ceiling)
                self.benchmark(BLOCK_MS,2,"initial")
                self.probe_synth_precision()
                measured={}
                ceiling_timing=self.benchmark(800,3,"ceiling-full")
                full=max(ceiling_timing)
                if sustainable(800,[full]):
                    # The existing quota is already fast enough on actual
                    # full frames. Avoid a costly global retune on every wake.
                    _tuned_threads=ceiling
                    fixed_timing=full
                    log.warning("RVC_CPU_TUNED threads=%d quota=%d fast_path_full_ms=%.1f",_tuned_threads,cpu_quota(),full)
                else:
                    for threads in sorted({min(2,ceiling),ceiling},reverse=True):
                        self.torch.set_num_threads(threads)
                        try:
                            long_ms=full if threads==ceiling else max(self.benchmark(800,3,"threads-full"))
                            measured[threads]=(long_ms,max(self.benchmark(400,3,"threads-short")))
                        except Exception:
                            log.exception("RVC_THREAD_PROBE_FAILED threads=%d",threads)
                    _tuned_threads=tune_for_realtime(measured) if measured else ceiling
                    log.warning("RVC_CPU_TUNED threads=%d quota=%d probe_ms=%s",_tuned_threads,cpu_quota(),measured)
                self.torch.set_num_threads(_tuned_threads)
        self.torch.set_num_threads(cpu_threads())
        if not hasattr(self,"fp32_infer"):self.probe_synth_precision()
        self.live_block_ms=BLOCK_MS
        self.legacy_short=False
        # For legacy fixed-frame consumers a verified full-size conversion
        # at the selected thread count is sufficient for this dedicated worker.
        if not adaptive_blocks and fixed_timing is not None:
            self.latency_ms[BLOCK_MS]=[fixed_timing]
            return
        # Probe the baseline, then bisect around the sustainable boundary.
        # The inference includes fixed context overhead, so smaller frames
        # should not be selected solely because a cold larger frame was slow.
        def shape(ms):
            try:
                timing=ceiling_timing if ms==800 and fixed_timing is not None else self.benchmark(ms,3,"shape")
                self.latency_ms[ms]=timing
                qualifies=sustainable(ms,timing)
                if ms==400:self.legacy_short=qualifies
                if qualifies:self.live_block_ms=min(self.live_block_ms,ms)
                log.warning("RVC_LATENCY_PROBE frame_ms=%d steady_ms=%s sustainable=%s threads=%d",ms,timing,qualifies,cpu_threads())
                return qualifies
            except Exception:
                if ms==800:raise
                log.exception("RVC_LATENCY_PROBE_FAILED frame_ms=%d",ms)
                return False
        try:shape(800)
        except Exception:
            original=getattr(self,"fp32_infer",None)
            if original is None:raise
            self.rvc.net_g.infer=original;self.fp32_infer=None
            self.latency_ms.clear()
            log.exception("RVC_SYNTH_BF16_CONVERSION_FALLBACK")
            return self._warmup(adaptive_blocks)
        if not adaptive_blocks:return
        if getattr(self,"before_probe",None) and min(self.latency_ms[800])>800:
            # No point warming all eight short and intermediate shapes on
            # a saturated host. Retest under normal load after startup.
            shape(320)
            log.warning("RVC_LATENCY_BUSY frame_ms=%d",self.live_block_ms)
            return
        if shape(400):
            if shape(200):
                if shape(160) and shape(100):shape(80)
            else:shape(320)
        else:
            if shape(560):shape(480)
            else:shape(640)
        # Keep kernels on the measured audio shapes warm. Benchmark the
        # first step down as well so a temporary load spike need not lock
        # every subsequent shot to a long latency.
        if self.live_block_ms>=560 and 320 not in self.latency_ms:
            shape(320)
        # Prime the actual frame shapes used during overload, including
        # the first fallback. Otherwise the first real syllable pays setup.
        if self.live_block_ms<800:
            fallback=next((n for n in sorted(BLOCK_SIZES) if n>=self.live_block_ms*1.3),800)
            if fallback not in self.latency_ms:
                try:self.benchmark(fallback,2,"fallback")
                except Exception:log.warning("RVC_FALLBACK_SHAPE_COLD frame_ms=%d",fallback)
        log.warning("RVC_LATENCY_SELECTED frame_ms=%d steady_ms=%s",self.live_block_ms,self.latency_ms.get(self.live_block_ms,[]))

    def remeasure_idle(self):
        # Called only under the per-model lock on an idle pool. This uses
        # isolated synthetic streams and leaves the live pitch cache intact.
        for ms in dict.fromkeys((self.live_block_ms,560,400,320,200,160,100,80)):
            if ms>self.live_block_ms:continue
            timing=self.benchmark(ms,3,"settled")
            self.latency_ms[ms]=timing
            if not sustainable(ms,timing):break
            self.live_block_ms=ms
            if ms==400:self.legacy_short=True
        log.warning("RVC_SETTLED frame_ms=%d measured_ms=%s",self.live_block_ms,self.latency_ms.get(self.live_block_ms))

    def observe_live_cost(self,ms,elapsed):
        # Repeated real-speech overruns promote subsequent streams without
        # expensive re-benchmarking or touching a currently running model.
        if 18<elapsed<ms*.63 and ms==self.live_block_ms:
            self._fast_live=getattr(self,"_fast_live",0)+1
            if self._fast_live>=5:
                lower=[n for n in sorted(getattr(self,"latency_ms",{})) if n<ms and max(self.latency_ms[n])<n]
                if lower:
                    self.live_block_ms=lower[-1]
                    log.warning("RVC_LIVE_FRAME_RECOVERED frame_ms=%d",self.live_block_ms)
                self._fast_live=0
        elif elapsed>18:self._fast_live=0
        if elapsed>=ms*.88:
            self._slow_live=getattr(self,"_slow_live",0)+1
        else:
            self._slow_live=max(0,getattr(self,"_slow_live",0)-1)
        if self._slow_live>=3 and self.live_block_ms<=ms and ms<800:
            self.live_block_ms=next((size for size in sorted(BLOCK_SIZES) if size>=ms*1.3),800)
            self._slow_live=0
            log.warning("RVC_LIVE_FRAME_ADAPTED frame_ms=%d measured_ms=%d",self.live_block_ms,elapsed)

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
        if (state is not None and state["rate"]==rate and seq in state.get("recent",{})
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
        if state is None or state["seq"]!=seq or state["rate"]!=rate:
            raise ValueError("Invalid stream sequence")
        self.rvc.cache_pitch.copy_(state["pitch"])
        self.rvc.cache_pitchf.copy_(state["pitchf"])
        raw=np.frombuffer(data,dtype="<i2").astype(np.float32)/32768
        g=math.gcd(rate,16000)
        signal=resample_poly(raw,16000//g,rate//g).astype(np.float32)
        if len(signal)!=block:
            raise ValueError("Resampling changed block size")
        # A client can enlarge its next frame during sustained CPU/WAN load.
        # Preserve the precise 290ms context, cached pitch and SOLA tail across
        # the boundary; no resetting the neural stream or losing a word.
        history=self.context+self.overlap+self.search
        buf=torch.empty(block+history,dtype=state["buf"].dtype)
        buf[:history]=state["buf"][-history:]
        buf[history:]=torch.from_numpy(signal)
        state["block_ms"]=block_ms
        # Skip neural work only for audio the existing gate already silences.
        # Preserve sequence, timing and the full input context for the next word.
        peak=float(buf.abs().max())
        if peak==0 or gated_silence(peak,state["cleanup"].gain,state["cleanup"].hold):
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

