import unittest
import numpy as np
from speech_cleanup import SpeechCleanup

class CleanupTests(unittest.TestCase):
    def test_synthesized_noise_muted_when_source_silent(self):
        n=32000
        t=np.arange(n)/40000
        audio=.03*np.sin(2*np.pi*180*t)
        result=SpeechCleanup().process(audio,np.zeros(12800,dtype=np.float32))
        self.assertLess(float(np.max(np.abs(result))),1e-7)

    def test_voiced_signal_keeps_duration_and_energy(self):
        t=np.arange(32000)/40000
        r=np.arange(12800)/16000
        audio=.12*np.sin(2*np.pi*180*t)
        out=SpeechCleanup().process(audio,.1*np.sin(2*np.pi*180*r))
        self.assertEqual(len(out),len(audio))
        self.assertTrue(np.isfinite(out).all())
        self.assertGreater(float(np.sqrt(np.mean(out[4000:]**2))),.065)

    def test_release_is_smooth_and_silence_eventually_closes(self):
        c=SpeechCleanup()
        t=np.arange(32000)/40000
        audio=.12*np.sin(2*np.pi*180*t)
        c.process(audio,np.full(12800,.08))
        out=c.process(audio,np.zeros(12800))
        self.assertGreater(float(np.max(np.abs(out[:1600]))),.01)
        self.assertLess(float(np.max(np.abs(out[-3200:]))),.0001)
