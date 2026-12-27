import asyncio
import logging
import unittest
from dataclasses import dataclass
from rvc_output import convert_audio, RVCClient

@dataclass
class Frame:
    data: bytes
    sample_rate: int=24000
    num_channels: int=1
    @property
    def samples_per_channel(self): return len(self.data)//(2*self.num_channels)

async def source(frames):
    for frame in frames: yield frame

async def collect(frames,convert):
    return b"".join([f.data async for f in convert_audio(source(frames),convert,Frame,logging.getLogger("test"))])

class OutputTests(unittest.IsolatedAsyncioTestCase):
    async def test_adaptive_first_syllable_and_unpadded_tail(self):
        for ms in (80,100,160,200,320,400,480,560,640,800):
            raw=b"\x10\x20"*32419
            tail=bytes(2400)
            sizes=[]
            async def convert(stream,seq,rate,data):
                nonlocal tail
                sizes.append(len(data)//48)
                result=tail+data[:-len(tail)]
                tail=data[-len(tail):]
                return result
            out=b"".join([f.data async for f in convert_audio(source([Frame(raw)]),
                  convert,Frame,logging.getLogger("test"),strict=True,block_ms=ms)])
            self.assertEqual(sizes[0],min(ms,320))
            self.assertEqual(out,raw)

    async def test_short_and_long_preserve_delay_and_duration(self):
        for length in (480,18000,19200,19320,40000):
            raw=b"".join((i%30000).to_bytes(2,"little") for i in range(length))
            tail=b"\x00"*2400
            async def convert(stream,seq,rate,data):
                nonlocal tail
                result=tail+data[:-len(tail)]
                tail=data[-len(tail):]
                return result
            frames=[Frame(raw[i:i+960]) for i in range(0,len(raw),960)]
            self.assertEqual(await collect(frames,convert),raw)

    async def test_fallback_keeps_unsent_audio(self):
        raw=b"\x01\x02"*50000
        tail=b"\x00"*2400
        async def convert(stream,seq,rate,data):
            nonlocal tail
            if seq==1: raise TimeoutError()
            result=tail+data[:-len(tail)]
            tail=data[-len(tail):]
            return result
        self.assertEqual(await collect([Frame(raw[i:i+960]) for i in range(0,len(raw),960)],convert),raw)

    async def test_stereo_bypasses_network(self):
        async def fail(*args): raise AssertionError()
        raw=b"\x01\x02"*960
        self.assertEqual(await collect([Frame(raw,24000,2)],fail),raw)

    def test_reject_public_endpoint(self):
        with self.assertRaises(ValueError): RVCClient("http://example.com:8080","token")

    async def test_stream_closed_on_success_and_transport_failure(self):
        from parody_pcm import ParodyPCM
        closed=[]
        async def close(stream): closed.append(stream)
        async def fail(*args): raise TimeoutError("busy")
        raw=b"\x01\x02"*24000
        frames=[Frame(raw[i:i+960]) for i in range(0,len(raw),960)]
        result=b"".join([f.data async for f in convert_audio(
            source(frames),fail,Frame,logging.getLogger("test"),
            close_stream=close,fallback_factory=ParodyPCM)])
        self.assertEqual(len(result),len(raw))
        self.assertEqual(len(closed),1)
        self.assertNotEqual(result,raw)

    async def test_strict_mode_never_emits_raw_voice_after_failure(self):
        raw=b"\x01\x02"*50000
        frames=[Frame(raw[i:i+960]) for i in range(0,len(raw),960)]
        async def fail(*args): raise TimeoutError("busy")
        output=b"".join([f.data async for f in convert_audio(
            source(frames),fail,Frame,logging.getLogger("test"),strict=True)])
        self.assertEqual(len(output),len(raw))
        self.assertEqual(output,bytes(len(raw)))

    async def test_strict_mode_does_not_switch_timbre_mid_utterance(self):
        raw=b"\x01\x02"*50000
        async def convert(stream,seq,rate,pcm):
            if seq>0: raise TimeoutError("busy")
            return b"\x03\x04"*(len(pcm)//2)
        output=b"".join([f.data async for f in convert_audio(
            source([Frame(raw[i:i+960]) for i in range(0,len(raw),960)]),
            convert,Frame,logging.getLogger("test"),strict=True)])
        self.assertEqual(len(output),len(raw))
        self.assertEqual(output[:2],b"\x03\x04")
        self.assertNotIn(b"\x01\x02",output)
        self.assertEqual(output[-960:],bytes(960))

    async def test_retry_keeps_same_stream_sequence_and_payload(self):
        c=RVCClient("http://hot-hat-rvc-cpu.railway.internal:8080","test")
        c._warm=True
        calls=[]
        def post(path,body,headers,timeout,limit):
            calls.append((path,body,headers.copy()))
            if len(calls)==1: raise RuntimeError("RVC HTTP 503")
            return body
        c._post=post
        pcm=b"\x01\x02"*19200
        self.assertEqual(await c.convert("a"*32,1,24000,pcm),pcm)
        self.assertEqual(calls[0],calls[1])

    async def test_prefetch_converts_next_block_while_playout_paused(self):
        from rvc_output import _prefetch_playout
        requested=asyncio.Event()
        async def produce():
            for i in range(38):
                yield Frame(bytes(960))
            requested.set()
            for i in range(40):
                yield Frame(bytes(960))
        out=_prefetch_playout(produce())
        try:
            first=await anext(out)
            self.assertEqual(len(first.data),960)
            self.assertTrue(requested.is_set())
            self.assertEqual(1+len([f async for f in out]),78)
        finally:
            await out.aclose()


    async def test_timed_game_uses_warmed_learned_rvc_with_single_bounded_request(self):
        client=RVCClient("http://hot-hat-rvc-cpu.railway.internal:8080","test")
        calls=[]
        def post(path,body,headers,timeout,limit):
            calls.append((path,timeout))
            return body
        client._post=post
        pcm=b"\x01\x02"*19200
        with self.assertRaisesRegex(RuntimeError,"RVC_GAME_NOT_WARM"):
            await client.convert_game("a"*32,0,24000,pcm)
        self.assertFalse(calls)
        client._warm=True
        self.assertEqual(await client.convert_game("a"*32,0,24000,pcm),pcm)
        self.assertEqual(calls,[("/convert",3.2)])


    async def test_fast_game_playout_never_falls_back_to_another_voice(self):
        raw=b"\x01\x02"*50000
        async def convert(stream,seq,rate,pcm):
            if seq>0: raise TimeoutError("busy")
            return b"\x03\x04"*(len(pcm)//2)
        output=b"".join([f.data async for f in convert_audio(
            source([Frame(raw[i:i+960]) for i in range(0,len(raw),960)]),
            convert,Frame,logging.getLogger("test"),strict=True,fast_playout=True)])
        self.assertEqual(len(output),len(raw))
        self.assertEqual(output[:2],b"\x03\x04")
        self.assertNotIn(b"\x01\x02",output)
        self.assertEqual(output[-960:],bytes(960))


    def test_game_agent_requires_learned_voice_and_has_no_forced_owner_mute(self):
        from pathlib import Path
        agent=(Path(__file__).resolve().parent/"agent.py").read_text()
        output=agent.split("async def realtime_audio_output_node",1)[1].split("def prime_first_explainer_hint",1)[0]
        self.assertIn("self.rvc_client.convert_game if game_voice else self.rvc_client.convert",output)
        self.assertIn("strict=True,fast_playout=game_voice",output)
        self.assertNotIn("fallback_factory",output)
        self.assertNotIn("ParodyPCM",output)
        self.assertNotIn("testOwnerCrocodileMute",agent)


class WarmupTests(unittest.IsolatedAsyncioTestCase):
    async def test_cold_start_survives_connection_refusal_timeouts_and_long_model_load(self):
        from rvc_output import PREPARE_WARMUP_SECONDS, wait_for_rvc
        client=RVCClient("http://hot-hat-rvc-cpu.railway.internal:8080","test")
        clock=[0.]
        progress=[]
        def post(path,body,headers,timeout,limit):
            self.assertEqual((path,headers["X-RVC-Wait"]),("/warmup","0"))
            if clock[0]<8:raise ConnectionRefusedError()
            if clock[0]<18:raise TimeoutError()
            if clock[0]<32:raise RuntimeError("RVC HTTP 503")
            if clock[0]<80:return b'{"device":"cpu","loading":true,"stage":"files"}'
            if clock[0]<130:return b'{"device":"cpu","loading":true,"stage":"model"}'
            if clock[0]<169:return b'{"device":"cpu","loading":true,"stage":"inference"}'
            return b'{"device":"cpu","ready":true,"block_ms":800}'
        client._post=post
        async def update(percent):
            progress.append(percent)
        async def sleep(delay):
            clock[0]+=delay
        self.assertTrue(await wait_for_rvc(client,PREPARE_WARMUP_SECONDS,update,
            clock=lambda:clock[0],sleep=sleep))
        self.assertTrue(client._warm)
        self.assertEqual(sorted(set(progress)),[10,15,22,32])
        self.assertEqual(progress,sorted(progress))

    async def test_stopped_preparation_is_not_retried(self):
        from rvc_output import wait_for_rvc
        client=RVCClient("http://hot-hat-rvc-cpu.railway.internal:8080","test")
        client._post=lambda *a:b'{"device":"cpu","loading":true,"stage":"model"}'
        async def stop(percent):raise RuntimeError("stopped")
        with self.assertRaisesRegex(RuntimeError,"stopped"):
            await wait_for_rvc(client,210,stop)
        self.assertFalse(client._warm)

    async def test_wrong_profile_cannot_be_declared_ready_and_missing_worker_times_out(self):
        from rvc_output import wait_for_rvc
        client=RVCClient("http://hot-hat-rvc-cpu.railway.internal:8080","test")
        client._post=lambda *a:b'{"device":"cpu","ready":true,"block_ms":800,"profile":"bogdan"}'
        with self.assertRaises(ValueError):
            await wait_for_rvc(client,5)
        self.assertFalse(client._warm)
        now=[0.]
        async def sleep(delay):now[0]+=delay
        def offline(*a):raise OSError("asleep")
        client._post=offline
        self.assertFalse(await wait_for_rvc(client,5,clock=lambda:now[0],sleep=sleep))
        self.assertEqual(now[0],5)
        self.assertFalse(client._warm)
