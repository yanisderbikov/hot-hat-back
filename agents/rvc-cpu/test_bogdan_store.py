import pathlib
import tempfile
import unittest
import zipfile
from unittest.mock import patch
import bogdan_store
import model_store

class BogdanStoreTests(unittest.TestCase):
    def test_distinct_immutable_model(self):
        self.assertNotEqual(bogdan_store.KEY,model_store.KEY)
        self.assertTrue(bogdan_store.KEY.startswith("private/rvc/bogdan/"))
        self.assertEqual(bogdan_store.ARCHIVE_BYTES,78569814)
        with tempfile.TemporaryDirectory() as tmp:
            p=pathlib.Path(tmp)/"bad.zip"
            with zipfile.ZipFile(p,"w") as z:
                z.writestr("../bad","bad")
            with self.assertRaises(ValueError):
                bogdan_store.validate_archive(p)
            with patch.object(bogdan_store,"s3") as s3:
                with self.assertRaises(ValueError):
                    bogdan_store.store_archive(p)
                s3.assert_not_called()
