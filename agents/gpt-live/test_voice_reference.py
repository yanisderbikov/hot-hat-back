import asyncio
import unittest
from voice_reference import ReferenceAssembler, CHUNK, RATE, MAX_PACKETS, feed_reference

REF="a"*32
def packet(seq,count,data,ref=REF):
    return b"HHV1"+ref.encode()+seq.to_bytes(2,"big")+count.to_bytes(2,"big")+data

class AssemblyTests(unittest.TestCase):
    def test_complete_once(self):
        a=ReferenceAssembler()
        for i in range(5):
            result=a.accept(packet(i,5,b"\x01\x00"*(CHUNK//2)))
        self.assertEqual(result,(REF,b"\x01\x00"*(RATE)))
        self.assertIsNone(a.accept(packet(0,5,b"\0"*CHUNK)))

    def test_malformed_and_wrong_sequence(self):
        a=ReferenceAssembler()
        self.assertIsNone(a.accept(packet(1,5,b"\0"*CHUNK)))
        self.assertIsNone(a.accept(packet(0,MAX_PACKETS+1,b"\0"*CHUNK)))
        self.assertIsNone(a.accept(packet(0,5,b"\0")))
        self.assertIsNone(a.accept(packet(0,5,b"\0"*CHUNK),now=0))
        self.assertIsNone(a.accept(packet(1,5,b"\0"*CHUNK,ref="b"*32),now=1))
        self.assertEqual(a.seq,1)
        self.assertIsNone(a.accept(packet(1,5,b"\0"*CHUNK),now=16))
        self.assertIsNone(a.id)

class FeedTests(unittest.IsolatedAsyncioTestCase):
    async def test_audio_frames_and_instructions(self):
        class Duplex:
            def __init__(self):
                self.events=[]
            def append_instructions(self,t): self.events.append(("text",t))
            def push_audio(self,p): self.events.append(("pcm",p))
        d=Duplex()
        async def no_sleep(_): pass
        self.assertTrue(await feed_reference(d,b"\x01\x00"*RATE,asyncio.Event(),lambda p:p,no_sleep))
        pcm=b"".join(p for t,p in d.events if t=="pcm")
        self.assertEqual(pcm[:RATE*2],b"\x01\x00"*RATE)
        self.assertEqual(pcm[RATE*2:],b"\0"*(RATE//10*2*6))
        self.assertEqual(d.events[0][0],"text")
        self.assertEqual(d.events[-1][0],"text")

    async def test_stopped_session_sends_no_audio(self):
        class Duplex:
            def append_instructions(self,t): pass
            def push_audio(self,p): raise AssertionError("Unexpected audio")
        stop=asyncio.Event()
        stop.set()
        async def no_sleep(_): pass
        self.assertFalse(await feed_reference(Duplex(),b"\0"*(RATE*2),stop,lambda p:p,no_sleep))

class ConfiguredReferenceTests(unittest.TestCase):
    def test_disabled_reference_does_not_decode(self):
        from voice_reference import load_configured_reference
        self.assertIsNone(load_configured_reference({}))

    def test_missing_and_corrupted_sample_rejected(self):
        from voice_reference import load_configured_reference
        with self.assertRaises(ValueError):
            load_configured_reference({"HOT_HAT_ZHIRIK_AUTO_REFERENCE":"true"})
        env={"HOT_HAT_ZHIRIK_AUTO_REFERENCE":"true"}
        for i in range(8):
            env[f"HOT_HAT_ZHIRIK_REF_PART_{i}"]="A"*(1600 if i<7 else 168)
        with self.assertRaisesRegex(ValueError,"integrity"):
            load_configured_reference(env,lambda _:b"")
