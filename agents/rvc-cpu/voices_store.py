"""Pinned user-supplied voice models. Separate private S3 keys, never overwrite Bogdan or 3D Zhirik."""
import json, os, pathlib, shutil, subprocess, zipfile, struct
from model_store import s3, file_digest

PROFILES=json.loads(pathlib.Path(__file__).with_name("voices_manifest.json").read_text())
def spec(profile):
    if profile not in PROFILES:
        raise ValueError("Unknown model")
    return PROFILES[profile]
def key(profile):
    return "private/rvc/voices/"+profile+"/"+spec(profile)["sha256"]+(".rar" if spec(profile)["file"].endswith(".rar") else ".zip")
def bucket():
    return os.environ["HOT_HAT_S3_BUCKET"]
def exists(profile):
    try:
        return s3().head_object(Bucket=bucket(),Key=key(profile))["ContentLength"]==spec(profile)["bytes"]
    except Exception as exc:
        if getattr(exc,"response",{}).get("Error",{}).get("Code") in ("404","NoSuchKey","NotFound"):
            return False
        raise
def verified(profile):
    if not exists(profile): return False
    try:
        # S3-compatible storage does not necessarily preserve custom metadata
        # in HEAD responses. The private marker key already includes the exact
        # pinned SHA-256, and is written only after a successful engine warmup.
        response=s3().get_object(Bucket=bucket(),Key=key(profile)+".verified")
        with response["Body"] as body:
            payload=body.read(129)
        expected=spec(profile)["sha256"]
        return payload in (b"rvc-verified-v1", ("rvc-verified-v2:"+expected).encode("ascii"))
    except Exception as exc:
        if getattr(exc,"response",{}).get("Error",{}).get("Code") in ("404","NoSuchKey","NotFound"):
            return False
        raise
def mark_verified(profile):
    s3().put_object(Bucket=bucket(),Key=key(profile)+".verified",Body=("rvc-verified-v2:"+spec(profile)["sha256"]).encode("ascii"),Metadata={"sha256":spec(profile)["sha256"]})
def validate(profile,path):
    m=spec(profile)
    if path.stat().st_size!=m["bytes"] or file_digest(path)!=m["sha256"]:
        raise ValueError("Archive hash mismatch")
def store(profile,path):
    validate(profile,path)
    s3().upload_file(str(path),bucket(),key(profile),ExtraArgs={"ContentType":"application/octet-stream"})
    return {"stored":True,"sha256":spec(profile)["sha256"],"bytes":spec(profile)["bytes"]}
def prepare_files(profile,root):
    m=spec(profile)
    root=pathlib.Path(root)/profile
    root.mkdir(mode=0o700,parents=True,exist_ok=True)
    archive=root/("model.rar" if m["file"].endswith(".rar") else "model.zip")
    try: validate(profile,archive)
    except (OSError,ValueError):
        part=archive.with_suffix(".part")
        try:
            s3().download_file(bucket(),key(profile),str(part))
            validate(profile,part)
            part.replace(archive)
        finally: part.unlink(missing_ok=True)
    for kind in ("model","index"):
        name=m[kind];dest=root/("voice.pth" if kind=="model" else "voice.index")
        part=dest.with_suffix(".part")
        try:
            with part.open("wb") as dst:
                if archive.suffix==".zip":
                    with zipfile.ZipFile(archive) as z:
                        info=z.getinfo(name)
                        if info.file_size!=m[kind+"Bytes"] or info.is_dir(): raise ValueError("Wrong archive entry")
                        with z.open(info) as src: shutil.copyfileobj(src,dst)
                else:
                    # Exact pre-pinned archive and exact entry, stdout only; no archive path extraction.
                    subprocess.run(["bsdtar","-xOf",str(archive),"--",name],stdout=dst,stderr=subprocess.DEVNULL,check=True,timeout=180)
            if part.stat().st_size!=m[kind+"Bytes"]: raise ValueError("Wrong model/index length")
            part.replace(dest)
        finally: part.unlink(missing_ok=True)
    return root/"voice.pth",root/"voice.index"

def prepare(profile,root,prepared=None):
    # File prefetch verifies the full pinned archive first. Runtime validation
    # of the exact architecture is still required before loading an Engine.
    m=spec(profile)
    model,index=prepared if prepared is not None else prepare_files(profile,root)
    import torch
    ckpt=torch.load(model,map_location="cpu",weights_only=True)
    dims=768 if m["version"]=="v2" else 256
    if not ckpt.get("f0") or ckpt.get("config",[])[-1]!=40000 or ckpt.get("version",m["version"])!=m["version"] or ckpt["weight"]["enc_p.emb_phone.weight"].shape[-1]!=dims:
        raise ValueError("Unexpected checkpoint architecture")
    with index.open("rb") as f:
        header=f.read(8)
    if len(header)!=8 or struct.unpack("<i",header[4:])[0]!=dims: raise ValueError("Index dimension mismatch")
    # The two older v1 checkpoints lack a version field. Normalize safely.
    if "version" not in ckpt: ckpt["version"]=m["version"];torch.save(ckpt,model)
    del ckpt
    return model,index

