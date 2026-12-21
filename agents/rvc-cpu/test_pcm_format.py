import unittest
from stream import Engine,block_bytes,pcm_block_ms,RATES,BLOCK_SIZES,sustainable,pick_threads,negotiated_block_ms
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
        self.assertEqual(pick_threads({1:(700,150),2:(500,103),4:(490,100)}),2)
        self.assertEqual(pick_threads({1:(1200,200),2:(900,130),4:(700,100)}),4)
        self.assertEqual(pick_threads({1:(950,300),2:(790,350),4:(600,400)}),4)
        self.assertEqual(negotiated_block_ms("2",80,True),80)
        self.assertEqual(negotiated_block_ms("2",560,False),800)
        self.assertEqual(negotiated_block_ms("3",560,False),560)
        self.assertEqual(negotiated_block_ms("1",80,True),400)
        self.assertEqual(negotiated_block_ms("1",80,False),800)
        self.assertEqual(negotiated_block_ms(None,80,True),800)
    def test_live_sustained_overruns_promote_frame(self):
        engine=object.__new__(Engine)
        engine.live_block_ms=400
        engine.legacy_short=False
        engine.observe_live_cost(400,450)
        engine.observe_live_cost(400,430)
        self.assertEqual(engine.live_block_ms,400)
        engine.observe_live_cost(400,410)
        self.assertEqual(engine.live_block_ms,560)
        self.assertEqual(engine.negotiated_block_ms("3"),560)
        for _ in range(3):engine.observe_live_cost(560,610)
        self.assertEqual(engine.live_block_ms,800)
if __name__=="__main__":unittest.main()
