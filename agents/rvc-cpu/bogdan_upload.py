"""Bounded resumable upload of the one pinned Bogdan archive."""
from pathlib import Path
from bogdan_store import ARCHIVE_BYTES
CHUNK_BYTES=512*1024

class ArchiveUpload:
    def __init__(self, path, total=ARCHIVE_BYTES):
        self.path=Path(path)
        self.total=total
    def offset(self):
        return self.path.stat().st_size if self.path.is_file() else 0
    def append(self, offset, data):
        if offset<0 or offset>=self.total or offset%CHUNK_BYTES or len(data)!=min(CHUNK_BYTES,self.total-offset):
            raise ValueError("Invalid chunk")
        current=self.offset()
        if offset<current:
            if offset+len(data)>current:
                raise ValueError("Partial chunk")
            with self.path.open("rb") as f:
                f.seek(offset)
                if f.read(len(data))!=data:
                    raise ValueError("Different chunk")
            return current
        if offset!=current:
            raise ValueError("Unexpected offset")
        self.path.parent.mkdir(mode=0o700,parents=True,exist_ok=True)
        with self.path.open("ab") as f:
            f.write(data)
        return self.offset()
    def reset(self):
        self.path.unlink(missing_ok=True)
