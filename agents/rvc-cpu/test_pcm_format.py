import unittest
from stream import block_bytes,pcm_block_ms,RATES
class PcmFormatTest(unittest.TestCase):
    def test_negotiated_short_and_legacy_formats(self):
        for rate in RATES:
            for ms in (400,800):
                self.assertEqual(pcm_block_ms(rate,block_bytes(rate,ms)),ms)
            with self.assertRaises(ValueError):
                pcm_block_ms(rate,block_bytes(rate)+1)
        with self.assertRaises(ValueError):
            pcm_block_ms(44100,35280)
if __name__=="__main__":unittest.main()
