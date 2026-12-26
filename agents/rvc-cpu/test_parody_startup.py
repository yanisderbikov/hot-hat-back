import asyncio
import os
import threading
import unittest
from types import SimpleNamespace
from unittest.mock import Mock, patch

import server
import stream


class ParodyStartupTests(unittest.IsolatedAsyncioTestCase):
    async def test_simultaneous_polls_and_wake_share_one_model(self):
        gate=threading.Event()
        def load():
            gate.wait(3)
            server.engine=object()
        request=SimpleNamespace(headers={"authorization":"Bearer test","x-rvc-wait":"0"})
        with patch.dict(os.environ,HOT_HAT_RVC_TOKEN="test",HOT_HAT_S3_BUCKET="test"), \
             patch.multiple(server,PROFILE="parody",engine=None,lock=asyncio.Lock(),
                            loading_task=None,retry_after=0), \
             patch.object(server,"get_engine",side_effect=load) as loader:
            await server.check_bogdan_archive()
            try:
                answers=await asyncio.gather(*(server.warmup(request) for _ in range(10)))
                self.assertTrue(all(not a["ready"] and a["loading"] for a in answers))
            finally:
                gate.set()
                await server.loading_task
            ready=await server.warmup(request)
            self.assertTrue(ready["ready"])
            self.assertEqual(ready["block_ms"],800)
            loader.assert_called_once()

    async def test_failed_load_is_retryable_without_competing_loads(self):
        request=SimpleNamespace(headers={"authorization":"Bearer test","x-rvc-wait":"0"})
        def load():
            if loader.call_count==1:raise OSError("cold")
            server.engine=object()
        with patch.dict(os.environ,HOT_HAT_RVC_TOKEN="test"), \
             patch.multiple(server,PROFILE="parody",engine=None,lock=asyncio.Lock(),
                            loading_task=None,retry_after=0,loading_stage="starting"), \
             patch.object(server,"get_engine",side_effect=load) as loader:
            await server.warmup(request)
            await server.loading_task
            self.assertEqual((await server.warmup(request))["stage"],"retry")
            self.assertEqual(loader.call_count,1)
            server.retry_after=0
            await server.warmup(request)
            await server.loading_task
            self.assertTrue((await server.warmup(request))["ready"])
            self.assertEqual(loader.call_count,2)

    def test_fixed_voice_proves_real_block_without_short_frame_sweep(self):
        candidate=object.__new__(stream.Engine)
        candidate.torch=Mock()
        candidate.probe_synth_precision=Mock()
        candidate.fp32_infer=None
        candidate.latency_ms={}
        candidate.benchmark=Mock(return_value=[412,434])
        with patch.object(stream,"_tuned_threads",None):
            candidate.warmup(adaptive_blocks=False)
        self.assertEqual(candidate.live_block_ms,800)
        self.assertEqual([call.args[0] for call in candidate.benchmark.call_args_list],[800,800])
