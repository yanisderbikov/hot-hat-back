"""Private, immutable RVC artifact. Verify archive digest before opening weights."""
import hashlib
import os
import pathlib
import tempfile
import zipfile

DIGEST = "978c52fdf579605261569dabf7b415ba348b11661a370b4e130dca60c58e1c3e"
ARCHIVE_BYTES = 77539023
KEY = "private/rvc/parody/" + DIGEST + ".zip"
MODEL = "parody_private.pth"
INDEX = "added_IVF360_Flat_nprobe_1_parody_private_v2.index"
EXPECTED = {MODEL, INDEX, "SHA256SUMS"}

def file_digest(path):
    with open(path, "rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()

def validate_archive(path, digest=DIGEST, size=ARCHIVE_BYTES):
    path = pathlib.Path(path)
    if path.stat().st_size != size or file_digest(path) != digest:
        raise ValueError("Unexpected model archive size or SHA-256")
    with zipfile.ZipFile(path) as z:
        entries = z.infolist()
        if len(entries) != len(EXPECTED) or {x.filename for x in entries} != EXPECTED:
            raise ValueError("Unexpected archive entries")
        if any(x.is_dir() or x.file_size <= 0 or x.file_size > 150_000_000 for x in entries):
            raise ValueError("Invalid model archive entry")
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            z.extractall(root)
            records = {}
            for line in (root/"SHA256SUMS").read_text().splitlines():
                checksum, name = line.split(maxsplit=1)
                name = name.lstrip("*")
                if name not in {MODEL, INDEX} or name in records:
                    raise ValueError("Unexpected checksum entry")
                records[name] = checksum
            if set(records) != {MODEL, INDEX} or any(file_digest(root/n)!=h for n,h in records.items()):
                raise ValueError("Model checksum mismatch")
            return records

def s3():
    import boto3
    from botocore.config import Config
    return boto3.client("s3", endpoint_url=os.environ["HOT_HAT_S3_ENDPOINT"],
        region_name=os.environ["HOT_HAT_S3_REGION"],
        aws_access_key_id=os.environ["HOT_HAT_S3_ACCESS_KEY"],
        aws_secret_access_key=os.environ["HOT_HAT_S3_SECRET_KEY"],
        config=Config(signature_version="s3v4",s3={"addressing_style":"path" if os.getenv("HOT_HAT_S3_FORCE_PATH_STYLE","true").lower()=="true" else "auto"},request_checksum_calculation="when_required",response_checksum_validation="when_required"))

def upload_url():
    return s3().generate_presigned_url("put_object",Params={"Bucket":os.environ["HOT_HAT_S3_BUCKET"],"Key":KEY,"ContentType":"application/zip"},ExpiresIn=600)

def prepare(root):
    root=pathlib.Path(root)
    root.mkdir(parents=True,exist_ok=True,mode=0o700)
    archive=root/"model.zip"
    if not archive.is_file() or archive.stat().st_size!=ARCHIVE_BYTES or file_digest(archive)!=DIGEST:
        tmp=root/"model.zip.part"
        try:
            s3().download_file(os.environ["HOT_HAT_S3_BUCKET"],KEY,str(tmp))
            validate_archive(tmp)
            tmp.replace(archive)
        finally:
            tmp.unlink(missing_ok=True)
    validate_archive(archive)
    with zipfile.ZipFile(archive) as z:
        z.extractall(root)
    return root/MODEL,root/INDEX
