import unittest, time, math
from array import array
from parody_pcm import ParodyPCM

def tone(rate, seconds, channels=1):
    return array("h", (int(10000*math.sin(2*math.pi*200*i/rate))
                       for i in range(int(rate*seconds)) for _ in range(channels))).tobytes()

class TestParodyPCM(unittest.TestCase):
    def test_length_continuity_energy_and_speed(self):
        rate=24000
        raw=tone(rate,1)
        started=time.monotonic()
        p=ParodyPCM(rate,1)
        out=b"".join(p.process(raw[i:i+960]) for i in range(0,len(raw),960))
        self.assertEqual(len(out),len(raw))
        self.assertEqual(out,ParodyPCM(rate,1).process(raw))
        self.assertNotEqual(raw,out)
        samples=array("h");samples.frombytes(out)
        rms=(sum(v*v for v in samples)/len(samples))**.5
        self.assertGreater(rms,1000)
        self.assertLessEqual(max(map(abs,samples)),32767)
        self.assertLess(time.monotonic()-started,2.0)
    def test_silence_and_stereo(self):
        self.assertEqual(ParodyPCM(48000,2).process(bytes(3840)),bytes(3840))
        raw=tone(48000,.1,2)
        self.assertEqual(len(ParodyPCM(48000,2).process(raw)),len(raw))
    def test_alignment(self):
        with self.assertRaises(ValueError):
            ParodyPCM(24000,1).process(b"1")
