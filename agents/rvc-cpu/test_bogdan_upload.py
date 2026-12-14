import tempfile
from pathlib import Path
import unittest
from bogdan_upload import ArchiveUpload, CHUNK_BYTES

class UploadTests(unittest.TestCase):
    def test_resume_and_retry(self):
        with tempfile.TemporaryDirectory() as root:
            path=Path(root)/"part"
            a=ArchiveUpload(path, CHUNK_BYTES+3)
            data=b"a"*CHUNK_BYTES
            self.assertEqual(a.offset(),0)
            with self.assertRaises(ValueError):
                a.append(CHUNK_BYTES,b"abc")
            self.assertEqual(a.append(0,data),CHUNK_BYTES)
            b=ArchiveUpload(path,CHUNK_BYTES+3)
            self.assertEqual(b.offset(),CHUNK_BYTES)
            self.assertEqual(b.append(0,data),CHUNK_BYTES)
            with self.assertRaises(ValueError):
                b.append(0,b"b"*CHUNK_BYTES)
            self.assertEqual(b.append(CHUNK_BYTES,b"abc"),CHUNK_BYTES+3)
            self.assertEqual(b.append(CHUNK_BYTES,b"abc"),CHUNK_BYTES+3)
            b.reset()
            self.assertEqual(b.offset(),0)
