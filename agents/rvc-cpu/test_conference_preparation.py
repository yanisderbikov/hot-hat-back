import asyncio
from concurrent.futures import ThreadPoolExecutor
import hashlib
from pathlib import Path
import sys
import tempfile
import time
from types import SimpleNamespace
import unittest
from unittest.mock import patch
import zipfile

import bogdan_store
import voices_server as worker


class ConferencePreparationTest(unittest.TestCase):
    def test_progress_tracks_actual_pipeline_and_eviction(self):
        with patch.object(worker,"prepared_files",{}),patch.object(worker,"engines",{}),patch.object(worker,"shared_features",None),patch.object(worker,"calibrating",set()):
            poll=lambda:worker.profile_progress("dasha")
            self.assertEqual(poll(),0)
            worker.prepared_files["dasha"]=("model","index")
            self.assertEqual(poll(),25)
            worker.shared_features=object()
            self.assertEqual(poll(),50)
            worker.calibrating.add("dasha")
            self.assertEqual(poll(),75)
            worker.calibrating.clear()
            worker.engines["dasha"]=object()
            self.assertEqual(poll(),100)
            del worker.engines["dasha"]
            self.assertEqual(poll(),50)

    def test_four_allowed_profiles_precache_without_loading_engine(self):
        with patch.object(worker, "active_streams", return_value=False), patch.object(worker,"prepare_files") as prepare:
            asyncio.run(worker.prepare_conference_files())
            self.assertEqual([c.args[0] for c in prepare.call_args_list], ["vini","toretto","dasha","ghost"])

    def test_does_not_prefetch_during_live_voice_processing(self):
        with patch.object(worker, "active_streams", side_effect=[False, True]), patch.object(worker, "prepare_files") as prepare:
            asyncio.run(worker.prepare_conference_files())
            prepare.assert_called_once_with("vini")

    def test_file_cache_coalesces_concurrent_prefetch_and_model_selection(self):
        with tempfile.TemporaryDirectory() as tmp:
            paths=(Path(tmp)/"voice.pth",Path(tmp)/"voice.index")
            for p in paths:p.write_bytes(b"verified fixture")
            def prepare(*args):
                time.sleep(.02)
                return paths
            with patch.object(worker,"prepared_files",{}),patch.object(worker.store,"prepare_files",side_effect=prepare) as load:
                with ThreadPoolExecutor(max_workers=4) as pool:
                    self.assertEqual(list(pool.map(worker.prepare_files,["vini"]*4)),[paths]*4)
                load.assert_called_once()
                self.assertEqual(worker.prepare_files("vini"),paths)
                load.assert_called_once()

    def test_shared_feature_model_is_initialized_only_once(self):
        model=object()
        fake_torch=SimpleNamespace(set_num_threads=lambda n:None,device=lambda name:name)
        fake_hubert=SimpleNamespace(load_hubert_model=unittest.mock.Mock(return_value=model),extract_hubert_features=object())
        with patch.object(worker,"shared_features",None),patch("cpu_features.optimize_hubert",return_value=model),patch.dict(sys.modules,{"torch":fake_torch,"infer.hubert":fake_hubert}):
            with ThreadPoolExecutor(max_workers=4) as pool:
                self.assertEqual(list(pool.map(lambda _:worker.prepare_features(),range(4))),[model]*4)
            fake_hubert.load_hubert_model.assert_called_once_with("cpu",False)

    def test_room_prepares_actual_engines_for_every_profile(self):
        loaded=[]
        async def ensure(profile,background=False):
            self.assertTrue(background)
            loaded.append(profile)
            return object()
        with patch.object(worker,"active_streams",return_value=False),patch.object(worker,"prepare_features"),patch.object(worker,"prepare_files"),patch.object(worker,"ensure_engine",side_effect=ensure),patch.object(worker,"engines",{}),patch.object(worker,"preparation_attempted",{}):
            asyncio.run(worker.prepare_conference_assets())
        self.assertCountEqual(loaded,worker.PREPARE_PROFILES)

    def test_slow_archive_does_not_block_other_engines(self):
        import threading
        started=threading.Event()
        loaded=[]
        def download(profile):
            if profile=="toretto" and not started.wait(2):
                raise TimeoutError("the other profile must be allowed to start")
        async def ensure(profile,background=False):
            loaded.append(profile)
            if profile=="vitya":started.set()
            return True
        with patch.object(worker,"PREPARE_PROFILES",("toretto","vitya")),patch.object(worker,"active_streams",return_value=False),patch.object(worker,"prepare_features"),patch.object(worker,"prepare_files",side_effect=download),patch.object(worker,"ensure_engine",side_effect=ensure),patch.object(worker,"engines",{}),patch.object(worker,"preparation_attempted",{}):
            asyncio.run(worker.prepare_conference_assets())
        self.assertEqual(loaded,["vitya","toretto"])

    def test_baseline_and_one_measured_shape_before_publication(self):
        for baseline,short,expected in [(561,420,560),(510,499,800),(287,270,400)]:
            engine=SimpleNamespace(latency_ms={800:[baseline]},live_block_ms=800,legacy_short=False,
                warmup=unittest.mock.Mock(),benchmark=unittest.mock.Mock(return_value=[short,short]))
            worker.warm_shared_engine(engine)
            engine.warmup.assert_called_once_with(adaptive_blocks=False)
            engine.benchmark.assert_called_once_with(400 if baseline<=320 else 560,3,"conversation")
            self.assertEqual(engine.live_block_ms,expected)
            self.assertEqual(engine.legacy_short,expected==400)
        engine.warmup.side_effect=RuntimeError("invalid model")
        with self.assertRaises(RuntimeError):worker.warm_shared_engine(engine)

    def test_idle_refinement_resumes_and_only_runs_once_per_engine(self):
        engine=object.__new__(worker.Engine)
        engine.streams={};engine.live_block_ms=560
        engine.remeasure_idle=unittest.mock.Mock(side_effect=[InterruptedError(),None])
        with patch.object(worker,"PREPARE_PROFILES",("vitya",)),patch.object(worker,"engines",{"vitya":engine}):
            async def check():
                with patch.object(worker,"requested_profiles",{"toretto"}):
                    await worker.prepare_conference_assets()
                    engine.remeasure_idle.assert_not_called()
                for _ in range(3):
                    await worker.prepare_conference_assets()
                    self.assertIsNone(engine.before_probe)
                self.assertTrue(engine.pool_tuned)
                self.assertEqual(engine.remeasure_idle.call_count,2)
            asyncio.run(check())

    def test_resident_models_are_reused_across_selections(self):
        async def run():
            first=await worker.ensure_engine("vini")
            second=await worker.ensure_engine("toretto")
            self.assertIsNot(first,second)
            self.assertIs(first,await worker.ensure_engine("vini"))
            self.assertEqual(set(worker.engines),{"vini","toretto"})
        with patch.object(worker,"engines",{}),patch.object(worker,"last_used",{}),patch.object(worker,"mark_profile_verified",new=unittest.mock.AsyncMock()),patch.object(worker,"resident_budget",return_value=True),patch.object(worker,"prepare_files"),patch.object(worker,"load",side_effect=lambda _:SimpleNamespace(streams={})) as load:
            asyncio.run(run())
            self.assertEqual(load.call_count,2)

    def test_live_audio_can_finish_while_another_voice_is_still_loading(self):
        import threading
        def load(profile):
            started.set()
            if not finish.wait(3):raise TimeoutError()
            return SimpleNamespace(streams={})
        async def run():
            slots=asyncio.Semaphore(1)
            with patch.object(worker,"compute_slots",slots):
                loading=asyncio.create_task(worker.ensure_engine("vini",background=True))
                try:
                    self.assertTrue(await asyncio.to_thread(started.wait,1))
                    await asyncio.wait_for(slots.acquire(),.3)
                    slots.release()
                    self.assertFalse(loading.done())
                finally:
                    finish.set()
                    await loading
        started=threading.Event();finish=threading.Event()
        with patch.object(worker,"model_init_lock",asyncio.Lock()),patch.object(worker,"engines",{"vitya":SimpleNamespace(streams={})}),patch.object(worker,"last_used",{}),patch.object(worker,"mark_profile_verified",new=unittest.mock.AsyncMock()),patch.object(worker,"resident_budget",return_value=True),patch.object(worker,"prepare_files"),patch.object(worker,"load",side_effect=load):
            asyncio.run(run())

    def test_warmup_pauses_between_probes_and_resumes_after_failed_pcm(self):
        import threading
        priority=worker.SpeechPriority()
        started=threading.Event()
        def probe():
            started.set()
            priority.before_probe()
        with ThreadPoolExecutor(max_workers=1) as pool:
            with self.assertRaisesRegex(ValueError,"cancelled"):
                with priority.live_block():
                    with priority.live_block():
                        pending=pool.submit(probe)
                        self.assertTrue(started.wait(1))
                    self.assertFalse(pending.done())
                    raise ValueError("cancelled")
            pending.result(1)
            self.assertEqual(priority.live,0)

    def test_bogdan_single_pass_preserves_all_hash_checks(self):
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp); folder=root/"bogdan";folder.mkdir()
            archive=folder/"model.zip"
            model=b"synthetic checkpoint";index=b"synthetic index"
            expected={bogdan_store.MODEL:(len(model),hashlib.sha256(model).hexdigest()),
                      bogdan_store.INDEX:(len(index),hashlib.sha256(index).hexdigest())}
            with zipfile.ZipFile(archive,"w") as z:
                z.writestr(bogdan_store.MODEL,model);z.writestr(bogdan_store.INDEX,index)
            fake_torch=SimpleNamespace(load=lambda *args,**kw:dict(version="v2",f0=True,config=[40000]))
            with patch.object(bogdan_store,"EXPECTED",expected),patch.object(bogdan_store,"ARCHIVE_BYTES",archive.stat().st_size),patch.object(bogdan_store,"DIGEST",hashlib.sha256(archive.read_bytes()).hexdigest()),patch.dict(sys.modules,{"torch":fake_torch}),patch.object(bogdan_store,"file_digest",wraps=bogdan_store.file_digest) as digest:
                m,i=bogdan_store.prepare(root)
                self.assertEqual((m.read_bytes(),i.read_bytes()),(model,index))
                digest.assert_called_once_with(archive)
                with patch.object(bogdan_store,"EXPECTED",{**expected,bogdan_store.INDEX:(len(index),"0"*64)}):
                    with self.assertRaisesRegex(ValueError,"entry digest"):
                        bogdan_store.prepare(root)

if __name__=="__main__":unittest.main()
