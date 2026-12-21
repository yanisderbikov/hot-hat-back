"""Immutable, separate Bogdan RVC artifact. Never replaces the parody model."""
import pathlib
import tempfile
import zipfile
import os
from model_store import s3, file_digest

DIGEST="7881c7488554a31784759b30316a352c049dccf8e4f5fe57a4b93c2c0016086d"
ARCHIVE_BYTES=78569814
KEY="private/rvc/bogdan/"+DIGEST+".zip"
MODEL="Bogdan_Valakas_e351_s2106.pth"
INDEX="added_IVF373_Flat_nprobe_1_Bogdan_v2.index"
EXPECTED={
    MODEL:(55238554,"8f4a84c7682ee309e90a79ad5d1143f44248089cf3826fe6b2236038299c1c6c"),
    INDEX:(46021499,"fc16eddf14d27a2a593769fa0d7002e45a1c2cb5fb4b5ab54fda14d75c86427b"),
}

def validate_archive(path):
    path=pathlib.Path(path)
    if path.stat().st_size!=ARCHIVE_BYTES or file_digest(path)!=DIGEST:
        raise ValueError("Wrong Bogdan archive digest or size")
    with zipfile.ZipFile(path) as z:
        entries=z.infolist()
        if len(entries)!=2 or {x.filename for x in entries}!=set(EXPECTED):
            raise ValueError("Unexpected archive entries")
        import hashlib
        for item in entries:
            size,digest=EXPECTED[item.filename]
            if item.is_dir() or item.file_size!=size:
                raise ValueError("Unexpected entry size")
            with z.open(item) as f:
                if hashlib.file_digest(f,"sha256").hexdigest()!=digest:
                    raise ValueError("Wrong entry digest")

def store_archive(path):
    validate_archive(path)
    s3().upload_file(str(path),os.environ["HOT_HAT_S3_BUCKET"],KEY,
                     ExtraArgs={"ContentType":"application/zip"})
    return {"stored":True,"sha256":DIGEST,"bytes":ARCHIVE_BYTES}

def prepare(root):
    root=pathlib.Path(root)/"bogdan"
    root.mkdir(parents=True,exist_ok=True,mode=0o700)
    archive=root/"model.zip"
    # The archive checksum covers its entire content. Do that exactly once
    # for each candidate, then verify each extracted entry during extraction,
    # rather than decompressing the complete archive three times.
    def archive_ok(path):
        return path.is_file() and path.stat().st_size==ARCHIVE_BYTES and file_digest(path)==DIGEST
    if not archive_ok(archive):
        part=root/"model.zip.part"
        try:
            s3().download_file(os.environ["HOT_HAT_S3_BUCKET"],KEY,str(part))
            if not archive_ok(part):raise ValueError("Wrong Bogdan archive digest or size")
            part.replace(archive)
        finally:
            part.unlink(missing_ok=True)
    import hashlib
    with zipfile.ZipFile(archive) as z:
        entries=z.infolist()
        if len(entries)!=2 or {x.filename for x in entries}!=set(EXPECTED):
            raise ValueError("Unexpected archive entries")
        for item in entries:
            size,digest=EXPECTED[item.filename]
            if item.is_dir() or item.file_size!=size:raise ValueError("Unexpected entry size")
            dest=root/item.filename
            part=dest.with_suffix(dest.suffix+".part")
            try:
                sha=hashlib.sha256()
                with z.open(item) as src,part.open("wb") as dst:
                    while chunk:=src.read(1024*1024):
                        sha.update(chunk)
                        dst.write(chunk)
                if part.stat().st_size!=size or sha.hexdigest()!=digest:raise ValueError("Wrong entry digest")
                part.replace(dest)
            finally:
                part.unlink(missing_ok=True)
    # Reject unsafe/unexpected checkpoints before legacy RVC loader sees them.
    import torch
    ckpt=torch.load(root/MODEL,map_location="cpu",weights_only=True)
    if ckpt.get("version")!="v2" or not ckpt.get("f0") or ckpt.get("config",[])[-1]!=40000:
        raise ValueError("Unsupported Bogdan checkpoint")
    del ckpt
    return root/MODEL,root/INDEX

