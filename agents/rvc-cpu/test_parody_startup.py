import asyncio
import os
import threading
import unittest
from types import SimpleNamespace
from unittest.mock import Mock, patch

import server
import stream


class ParodyStartupTests(unittest.IsolatedAsyncioTestCase):
    async def test_shirik_worker_uses_pinned_archive_and_negotiates_frames(self):
        proc=Mock(live_block_ms=200)
        proc.negotiated_block_ms.return_value=200
        with patch.multiple(server,PROFILE="parody",engine=None,loading_stage="starting"), \
             patch.object(server.voices_store,"prepare",return_value=("weights","features")) as prepare, \
             patch.object(server,"Engine",return_value=proc),patch.dict(os.environ,HOT_HAT_RVC_TOKEN="test"):
            server.get_engine()
            self.assertEqual(prepare.call_args.args[0],"shirik")
            proc.warmup.assert_called_once_with(adaptive_blocks=True)
            ready=await server.warmup(SimpleNamespace(headers={"authorization":"Bearer test","x-rvc-short-blocks":"3"}))
            self.assertEqual(ready["block_ms"],200)
            self.assertEqual(ready["sha256"],server.voices_store.spec("shirik")["sha256"])

    async def test_idle_recheck_yields_to_conversion_before_next_probe(self):
        import unittest.mock
        proc=Mock(streams={})
        probes=[]
        def measure():
            proc.before_probe()
            probes.append(1)
            server.audio_requested=True
            proc.before_probe()
            probes.append(2)
        proc.remeasure_idle.side_effect=measure
        with patch.multiple(server,engine=proc,lock=asyncio.Lock(),audio_requested=False), \
             patch.object(asyncio,"sleep",new=unittest.mock.AsyncMock()):
            await server.check_idle_model(proc)
        self.assertEqual(probes,[1])
        self.assertIsNone(proc.before_probe)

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
