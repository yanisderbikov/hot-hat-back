import unittest
from stream import block_bytes,pcm_block_ms,RATES,BLOCK_SIZES,sustainable,pick_threads,negotiated_block_ms
class PcmFormatTest(unittest.TestCase):
    def test_negotiated_short_and_legacy_formats(self):
        for rate in RATES:
            for ms in BLOCK_SIZES:
                self.assertEqual(pcm_block_ms(rate,block_bytes(rate,ms)),ms)
            with self.assertRaises(ValueError):
                pcm_block_ms(rate,block_bytes(rate)+1)
        with self.assertRaises(ValueError):
            pcm_block_ms(44100,35280)
    def test_latency_qualification_and_versioned_negotiation(self):
        self.assertTrue(sustainable(80,[38,45,52]))
        self.assertFalse(sustainable(80,[39,61]))
        self.assertFalse(sustainable(200,[130,170]))
        self.assertEqual(pick_threads({1:150,2:103,4:100}),2)
        self.assertEqual(pick_threads({1:200,2:130,4:100}),4)
        self.assertEqual(negotiated_block_ms("2",80,True),80)
        self.assertEqual(negotiated_block_ms("1",80,True),400)
        self.assertEqual(negotiated_block_ms("1",80,False),800)
        self.assertEqual(negotiated_block_ms(None,80,True),800)
if __name__=="__main__":unittest.main()
