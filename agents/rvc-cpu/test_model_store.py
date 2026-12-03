import hashlib
import pathlib
import tempfile
import unittest
import zipfile
from model_store import validate_archive, MODEL, INDEX
from stream import block_bytes

class ModelStoreTests(unittest.TestCase):
    def test_verified_archive(self):
        with tempfile.TemporaryDirectory() as d:
            p=pathlib.Path(d)/"test.zip"
            model,index=b"model",b"index"
            with zipfile.ZipFile(p,"w") as z:
                z.writestr(MODEL,model)
                z.writestr(INDEX,index)
                z.writestr("SHA256SUMS",f"{hashlib.sha256(model).hexdigest()}  {MODEL}\n{hashlib.sha256(index).hexdigest()}  {INDEX}\n")
            digest=hashlib.sha256(p.read_bytes()).hexdigest()
            self.assertEqual(set(validate_archive(p,digest,p.stat().st_size)),{MODEL,INDEX})
            with self.assertRaises(ValueError):
                validate_archive(p,"0"*64,p.stat().st_size)

    def test_block_sizes(self):
        self.assertEqual(block_bytes(24000),38400)
        self.assertEqual(block_bytes(48000),76800)
        with self.assertRaises(ValueError):
            block_bytes(44100)
