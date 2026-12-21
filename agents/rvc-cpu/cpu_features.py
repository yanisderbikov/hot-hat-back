"""Conservative CPU mixed precision probes; the trained FP32 weights stay intact."""
import logging
import os
import time
from functools import lru_cache
from pathlib import Path

log=logging.getLogger("rvc.cpu_features")

@lru_cache(maxsize=1)
def bf16_supported():
    try:
        flags=set(Path("/proc/cpuinfo").read_text().lower().split())
        return bool(flags.intersection({"avx512_bf16","amx_bf16","bf16","svebf16"}))
    except OSError:
        return False

def qualifies(pairs):
    return bool(pairs) and all(
        min_cos>=.985 and mean_cos>=.995 and .97<=norm_ratio<=1.03
        and fast_ms<=base_ms*.80
        for min_cos,mean_cos,norm_ratio,base_ms,fast_ms in pairs
    )

def optimize_hubert(model,torch,extract):
    # INT8 was measured on Railway and rejected by the quality guard.
    # Try native BF16 arithmetic only on an explicitly capable CPU. We
    # do not quantize/store new weights and always preserve FP32 outputs.
    if os.getenv("RVC_PROBE_HUBERT_BF16","false").lower()!="true":
        # Identical pinned embeddings failed quality gates on both Railway
        # workers in repeated runs; keep FP32 rather than repeat cold tests.
        log.warning("RVC_HUBERT_FP32_PINNED")
        return model
    if not bf16_supported():
        log.warning("RVC_CPU_BF16_UNSUPPORTED")
        return model
    original=model.forward
    def fast(*args,**kwargs):
        with torch.autocast(device_type="cpu",dtype=torch.bfloat16):
            output=original(*args,**kwargs)
        output.last_hidden_state=output.last_hidden_state.float()
        if output.hidden_states is not None:
            output.hidden_states=tuple(x.float() for x in output.hidden_states)
        return output
    try:
        pairs=[]
        with torch.inference_mode():
            for version in ("v1","v2"):
                for n in (6240,11040):
                    t=torch.arange(n,dtype=torch.float32)/16000
                    source=((torch.sin(2*torch.pi*(95*t+85*t*t))+.4*torch.sin(2*torch.pi*280*t))*
                        (.08+.04*torch.sin(2*torch.pi*9*t))+.012*torch.sin(2*torch.pi*(861*t+177*t*t))).view(1,-1)
                    model.forward=original
                    baseline=extract(model,source,version).float()
                    model.forward=fast
                    candidate=extract(model,source,version).float()
                    if baseline.shape!=candidate.shape or not torch.isfinite(candidate).all():
                        raise ValueError("Invalid BF16 embeddings")
                    cos=torch.nn.functional.cosine_similarity(baseline,candidate,dim=-1)
                    norm_ratio=(torch.linalg.vector_norm(candidate)/(torch.linalg.vector_norm(baseline)+1e-9)).item()
                    timings=[]
                    for fn in (original,fast):
                        model.forward=fn
                        started=time.monotonic()
                        for _ in range(2):extract(model,source,version)
                        timings.append((time.monotonic()-started)*500)
                    pairs.append((float(cos.min()),float(cos.mean()),norm_ratio,*timings))
        if qualifies(pairs):
            model.forward=fast
            model._hot_hat_fp32_forward=original
            log.warning("RVC_HUBERT_BF16_SELECTED probes=%s",[tuple(round(v,4) for v in p) for p in pairs])
            return model
        log.warning("RVC_HUBERT_BF16_REJECTED probes=%s",[tuple(round(v,4) for v in p) for p in pairs])
    except Exception:
        log.exception("RVC_HUBERT_BF16_UNAVAILABLE")
    model.forward=original
    return model

def restore_hubert(model):
    original=getattr(model,"_hot_hat_fp32_forward",None)
    if original is None:
        return False
    model.forward=original
    del model._hot_hat_fp32_forward
    return True

def audio_similarity(np,reference,candidate):
    # Check synthetic conversion energy and a spectral envelope instead of
    # exact phases (the RVC synthesizer includes stochastic excitation).
    a=np.frombuffer(reference,dtype="<i2").astype(np.float64)
    b=np.frombuffer(candidate,dtype="<i2").astype(np.float64)
    if not len(a) or a.shape!=b.shape or np.linalg.norm(a)<1 or np.linalg.norm(b)<1:
        return 0.0,0.0
    x=np.abs(np.fft.rfft(a*np.hanning(len(a))))
    y=np.abs(np.fft.rfft(b*np.hanning(len(b))))
    # Smooth narrowband shifts with 8-bin windows.
    x=np.convolve(x,np.ones(8)/8,mode="same");y=np.convolve(y,np.ones(8)/8,mode="same")
    return float(np.dot(x,y)/(np.linalg.norm(x)*np.linalg.norm(y)+1e-9)),float(np.linalg.norm(b)/np.linalg.norm(a))

def synth_qualifies(base_ms,fast_ms,pairs):
    return bool(pairs) and fast_ms<=base_ms*.8 and all(cos>=.985 and .90<=ratio<=1.10 for cos,ratio in pairs)
