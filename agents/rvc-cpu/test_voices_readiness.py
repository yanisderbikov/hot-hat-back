import io
import unittest
from unittest.mock import patch
import voices_store as store

class VoiceReadinessTests(unittest.TestCase):
    def test_legacy_marker_without_metadata_remains_valid(self):
        class Storage:
            def head_object(self, **kwargs):
                return {"ContentLength":store.spec("potsyk")["bytes"]}
            def get_object(self, **kwargs):
                return {"Body":io.BytesIO(b"rvc-verified-v1")}
        with patch.object(store,"s3",return_value=Storage()),patch.object(store,"bucket",return_value="test"):
            self.assertTrue(store.verified("potsyk"))
    def test_marker_must_match_exact_profile_and_digest(self):
        class Storage:
            def head_object(self, **kwargs):
                return {"ContentLength":store.spec("potsyk")["bytes"]}
            def get_object(self, **kwargs):
                return {"Body":io.BytesIO(b"rvc-verified-v2:wrong")}
        with patch.object(store,"s3",return_value=Storage()),patch.object(store,"bucket",return_value="test"):
            self.assertFalse(store.verified("potsyk"))
    def test_missing_archive_never_ready(self):
        with patch.object(store,"exists",return_value=False):
            self.assertFalse(store.verified("potsyk"))
