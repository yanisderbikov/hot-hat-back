"""Benchmark CPU-only HuBERT optimizations without changing RVC voice weights.

The float32 encoder stays the default. A dynamically quantized linear encoder
may be substituted only when measured faster and very close in embedding
space, for both RVC feature versions, on dissimilar synthetic probes.
"""
import gc
import logging
import time

log=logging.getLogger("rvc.cpu_features")

def qualifies(pairs):
    return bool(pairs) and all(
        min_cos>=.985 and mean_cos>=.995 and .97<=norm_ratio<=1.03
        and fast_ms<=base_ms*.80
        for min_cos,mean_cos,norm_ratio,base_ms,fast_ms in pairs
    )

def optimize_hubert(model,torch,extract):
    # Dynamic quantization is CPU-only. Do not change the pitch extractor,
    # retrieval index, trained synthesizer, sample rate, or speech cleanup.
    if "fbgemm" not in torch.backends.quantized.supported_engines and "x86" not in torch.backends.quantized.supported_engines:
        return model
    try:
        fast=torch.ao.quantization.quantize_dynamic(model,{torch.nn.Linear},dtype=torch.qint8,inplace=False).eval()
        pairs=[]
        with torch.inference_mode():
            for version in ("v1","v2"):
                for n in (6240,11040):
                    t=torch.arange(n,dtype=torch.float32)/16000
                    # Non-stationary pitched and unvoiced energy, no user audio.
                    source=((torch.sin(2*torch.pi*(95*t+85*t*t))+.4*torch.sin(2*torch.pi*280*t))*
                        (.08+.04*torch.sin(2*torch.pi*9*t))+.012*torch.sin(2*torch.pi*(861*t+177*t*t))).view(1,-1)
                    baseline=extract(model,source,version).float()
                    candidate=extract(fast,source,version).float()
                    if baseline.shape!=candidate.shape or not torch.isfinite(candidate).all():
                        log.warning("RVC_HUBERT_INT8_REJECTED invalid embeddings")
                        return model
                    cos=torch.nn.functional.cosine_similarity(baseline,candidate,dim=-1)
                    norm_ratio=(torch.linalg.vector_norm(candidate)/(torch.linalg.vector_norm(baseline)+1e-9)).item()
                    timings=[]
                    for current in (model,fast):
                        started=time.monotonic()
                        for _ in range(2):extract(current,source,version)
                        timings.append((time.monotonic()-started)*500)
                    pairs.append((float(cos.min()),float(cos.mean()),norm_ratio,*timings))
        if qualifies(pairs):
            fast._hot_hat_int8=True
            log.warning("RVC_HUBERT_INT8_SELECTED probes=%s",[tuple(round(v,4) for v in p) for p in pairs])
            return fast
        log.warning("RVC_HUBERT_INT8_REJECTED probes=%s",[tuple(round(v,4) for v in p) for p in pairs])
    except Exception:
        # Unsupported CPU operators or quantization must never prevent the
        # original models from loading and working.
        log.exception("RVC_HUBERT_INT8_UNAVAILABLE")
    finally:
        gc.collect()
    return model
