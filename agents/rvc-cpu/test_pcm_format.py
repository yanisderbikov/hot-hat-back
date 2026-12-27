import unittest
from stream import Engine,block_bytes,pcm_block_ms,RATES,BLOCK_SIZES,sustainable,pick_threads,negotiated_block_ms
class PcmFormatTest(unittest.TestCase):
    def test_only_already_gated_history_is_skipped(self):
        from stream import gated_silence
        self.assertTrue(gated_silence(.0008,0,0))
        self.assertFalse(gated_silence(.0012,0,0))
        self.assertFalse(gated_silence(.0001,.001,0))
        self.assertFalse(gated_silence(0,0,1))

    def test_compute_thread_keeps_state_separate_from_storage(self):
        import asyncio,threading
        from stream import run_inference
        async def verify():
            for _ in range(4):
                self.assertTrue((await run_inference(lambda:threading.current_thread().name)).startswith("voice-pcm"))
        asyncio.run(verify())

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
    def test_busy_deploy_does_not_permanently_halve_throughput(self):
        from stream import tune_for_realtime
        self.assertEqual(tune_for_realtime({4:(1117,652),2:(736,796)}),4)
        self.assertEqual(tune_for_realtime({4:(500,200),2:(455,155)}),2)
        engine=object.__new__(Engine)
        engine.live_block_ms=800
        engine.latency_ms={}
        engine.benchmark=lambda ms,count,tag:[210,245]
        engine.remeasure_idle()
        self.assertEqual(engine.live_block_ms,320)
        self.assertTrue(engine.legacy_short)

    def test_live_recovery_needs_measured_smaller_shape_and_real_frames(self):
        engine=object.__new__(Engine)
        engine.live_block_ms=800
        engine.latency_ms={560:[400,420],640:[820,700]}
        for _ in range(10):engine.observe_live_cost(800,1)
        self.assertEqual(engine.live_block_ms,800)
        for _ in range(5):engine.observe_live_cost(800,380)
        self.assertEqual(engine.live_block_ms,560)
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
