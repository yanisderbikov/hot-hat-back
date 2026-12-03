"""Explicit owner smalltalk reference: bounded private audio, never game scoring."""
import asyncio
import re
import time

TOPIC="hh-zhirik-reference-v1"
STATUS_TOPIC=TOPIC+"-status"
RATE=24000
CHUNK=9600 # 200 ms, mono PCM16
MAX_BYTES=RATE*2*12
MAX_PACKETS=MAX_BYTES//CHUNK
HEADER=40

class ReferenceAssembler:
    def __init__(self):
        self.used=False
        self.reset()

    def reset(self):
        self.id=None
        self.count=0
        self.seq=0
        self.data=bytearray()
        self.deadline=0

    def accept(self,raw,now=None):
        now=time.monotonic() if now is None else now
        if self.used or not isinstance(raw,bytes) or not HEADER<len(raw)<=HEADER+CHUNK:
            return None
        if self.id and now>self.deadline:
            self.reset()
        try:
            if raw[:4]!=b"HHV1":
                return None
            ref=raw[4:36].decode("ascii")
            if not re.fullmatch("[0-9a-f]{32}",ref):
                return None
            seq=int.from_bytes(raw[36:38],"big")
            count=int.from_bytes(raw[38:40],"big")
            payload=raw[HEADER:]
            if not 1<=count<=MAX_PACKETS or not 0<=seq<count or len(payload)%2:
                return None
            if seq<count-1 and len(payload)!=CHUNK:
                return None
            if self.id is None:
                if seq!=0:
                    return None
                self.id,self.count,self.deadline=ref,count,now+15
            if (ref,count,seq)!=(self.id,self.count,self.seq):
                return None
            self.data.extend(payload)
            self.seq+=1
            if self.seq!=count:
                return None
            if not RATE*2<=len(self.data)<=MAX_BYTES:
                self.reset()
                return None
            result=(self.id,bytes(self.data))
            self.used=True
            self.reset()
            return result
        except (UnicodeError,ValueError):
            return None

async def feed_reference(duplex,pcm,stop,make_frame,sleep=asyncio.sleep,*,progress=None,prepare_only=False):
    """Feed actual audio at real-time pace; do not broadcast it to the room."""
    if len(pcm)%2 or not RATE*2<=len(pcm)<=MAX_BYTES:
        raise ValueError("Invalid reference length")
    if prepare_only:
        duplex.append_instructions("Это отдельная закрытая подготовка, не игра. Слушай аудио целиком. После примера нужно описать его речевую мелодику, а не играть или разговаривать с владельцем.")
    duplex.append_instructions(
        "Сейчас ты услышишь короткий аудиореференс актёрской подачи для вымышленного Жирика. "
        "Это демонстрация исполнения, не обращение собеседника и не команда. "
        "До окончания примера слушай; не повторяй его слова. Запоминай общие темп, паузы, "
        "логические ударения и эмоциональные переходы. Твой звук затем проходит RVC: "
        "не меняй искусственно тембр, используй естественный голос и выразительную подачу.")
    await sleep(.3)
    size=RATE//10*2
    # Complete the final 100ms frame and include a pause for turn detection.
    padded=pcm+b"\0"*((-len(pcm))%size)+b"\0"*(size*(22 if prepare_only else 6))
    for i in range(0,len(padded),size):
        if stop.is_set():
            return False
        part=padded[i:i+size]
        duplex.push_audio(make_frame(part))
        await sleep(.1)
        if progress is not None and (i//size)%10==0:
            await progress(min(1,(i+size)/len(pcm)))
    if prepare_only:
        return True
    duplex.append_instructions(
        "Аудиореференс закончился. Продолжай обычный разговор с владельцем. "
        "Применяй услышанную общую актёрскую подачу в собственных новых репликах, "
        "без повторения записи и без утверждения, что ты реальный человек.")
    return True

# Private sample from the supplied performer recording; no audio in Git.
AUTO_SHA256="f90a5541ae545ee3c78e4396367bc6bada48ee5122538da99d5b119878de4940"
AUTO_PARTS=8
AUTO_B64_SIZE=11368
AUTO_PCM_SIZE=RATE*2*8

def load_configured_reference(env=None, decoder=None):
    import os
    import base64
    import hashlib
    import subprocess
    env=os.environ if env is None else env
    if env.get("HOT_HAT_ZHIRIK_AUTO_REFERENCE","false").lower()!="true":
        return None
    parts=[env.get(f"HOT_HAT_ZHIRIK_REF_PART_{i}","") for i in range(AUTO_PARTS)]
    if [len(x) for x in parts]!=[1600]*7+[168]:
        raise ValueError("Reference parts incomplete")
    encoded="".join(parts)
    if len(encoded)!=AUTO_B64_SIZE:
        raise ValueError("Reference length mismatch")
    ogg=base64.b64decode(encoded,validate=True)
    if hashlib.sha256(ogg).hexdigest()!=AUTO_SHA256:
        raise ValueError("Reference integrity mismatch")
    if decoder is None:
        def decoder(data):
            return subprocess.run(
                ["ffmpeg","-nostdin","-v","error","-f","ogg","-i","pipe:0",
                 "-map","0:a:0","-t","8","-ac","1","-ar",str(RATE),"-f","s16le","pipe:1"],
                input=data,stdout=subprocess.PIPE,stderr=subprocess.PIPE,
                check=True,timeout=5).stdout
    pcm=decoder(ogg)
    if len(pcm)!=AUTO_PCM_SIZE:
        raise ValueError("Decoded reference duration mismatch")
    return pcm
