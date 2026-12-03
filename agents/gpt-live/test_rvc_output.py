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
