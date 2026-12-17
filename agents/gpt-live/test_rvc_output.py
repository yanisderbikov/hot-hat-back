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
