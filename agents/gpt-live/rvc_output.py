"""Opt-in CPU RVC transport. Preserve PCM duration, interruption and raw fallback."""
import asyncio
import http.client
import json
import os
import uuid
from urllib.parse import urlsplit

BLOCK_MS=800
BLOCKS=(80,100,160,200,320,400,480,560,640,800)
VOICE_DIGEST="e47c05eab002da92e0ee83adfc4f66499bc804a6f87df91193f719f54ff45038"
DELAY_MS=50
RATES={16000,24000,32000,40000,48000}
INTERNAL_HOST="hot-hat-rvc-cpu.railway.internal"

class RVCClient:
    def __init__(self,url,token):
        parts=urlsplit(url)
        if parts.scheme!="http" or parts.hostname!=INTERNAL_HOST or parts.port!=8080 or parts.path not in ("","/") or parts.username or parts.password or parts.query or parts.fragment or not token:
            raise ValueError("Invalid private RVC configuration")
        self.host=parts.hostname
        self.port=parts.port
        self.token=token
        self._warm=False
        self.block_ms=BLOCK_MS

    @classmethod
    def from_env(cls):
        if os.getenv("HOT_HAT_RVC_ENABLED","false").lower()!="true":
            return None
        try:
            return cls(os.getenv("HOT_HAT_RVC_URL",""),os.getenv("HOT_HAT_RVC_TOKEN",""))
        except ValueError:
            return None

    def _post(self,path,body,headers,timeout,limit):
        conn=http.client.HTTPConnection(self.host,self.port,timeout=timeout)
        try:
            conn.request("POST",path,body=body,headers={"Authorization":"Bearer "+self.token,**headers})
            res=conn.getresponse()
            if res.status!=200:
                raise RuntimeError("RVC HTTP "+str(res.status))
            data=res.read(limit+1)
            if len(data)>limit:
                raise ValueError("Oversize RVC response")
            return data
        finally:
            conn.close()

    def _accept(self,result):
        if (result.get("profile","parody")!="parody" or
            result.get("sha256",VOICE_DIGEST)!=VOICE_DIGEST):
            raise ValueError("Wrong parody model")
        ms=result.get("block_ms",BLOCK_MS)
        if type(ms) is not int or ms not in BLOCKS:
            raise ValueError("Unsupported RVC block")
        self.block_ms=ms
        self._warm=True

    def poll_warmup(self):
        # Older services may still block on /warmup. A timeout here only
        # ends this poll, never the single model loader on the service.
        if self._warm:
            return "ready"
        result=json.loads(self._post("/warmup",b"",{"X-RVC-Wait":"0","X-RVC-Short-Blocks":"3"},6,2048))
        if result.get("device")!="cpu" or result.get("profile","parody")!="parody":
            raise ValueError("Unexpected RVC profile")
        if result.get("ready") is True:
            self._accept(result)
            return "ready"
        if result.get("loading") is True:
            return result.get("stage","starting")
        raise ValueError("Unexpected RVC response")

    def warmup(self):
        result=json.loads(self._post("/warmup",b"",{"X-RVC-Short-Blocks":"3"},38,2048))
        if result.get("ready") is not True or result.get("device")!="cpu":
            self._warm=False
            raise RuntimeError("RVC is not ready")
        self._accept(result)

    async def close_stream(self,stream):
        try:
            await asyncio.wait_for(asyncio.to_thread(self._post,"/stream/close",b"",
                {"X-Stream-Id":stream},1,1024),timeout=1.2)
        except Exception:
            pass

    async def convert_game(self,stream,seq,rate,pcm):
        # The shared background warmup is owned by the agent. Use the same
        # learned model and allow a full normal conversion request rather
        # than switching timbre after an overly aggressive 1.55s cutoff.
        if not self._warm:
            raise RuntimeError("RVC_GAME_NOT_WARM")
        headers={"Content-Type":"application/octet-stream","X-Stream-Id":stream,
            "X-Sequence":str(seq),"X-Sample-Rate":str(rate)}
        return await asyncio.wait_for(asyncio.to_thread(self._post,"/convert",pcm,
            headers,3.2,len(pcm)),timeout=3.4)

    async def convert(self,stream,seq,rate,pcm):
        # First block must never escape as the stock voice during cold startup.
        if seq==0 and not self._warm:
            await asyncio.wait_for(asyncio.to_thread(self.warmup),timeout=40)
        headers={"Content-Type":"application/octet-stream","X-Stream-Id":stream,
            "X-Sequence":str(seq),"X-Sample-Rate":str(rate)}
        for attempt in range(3):
            try:
                return await asyncio.wait_for(asyncio.to_thread(self._post,"/convert",pcm,
                    headers,3.2,len(pcm)),timeout=3.4)
            except (TimeoutError,OSError,http.client.HTTPException,RuntimeError) as exc:
                # A lost HTTP response may already have advanced the RVC state.
                # The server replays the same sequence and bytes idempotently.
                if isinstance(exc,RuntimeError) and str(exc) not in ("RVC HTTP 503","RVC HTTP 502","RVC HTTP 504","RVC HTTP 429"):
                    self._warm=False
                    raise
                if attempt==2:
                    self._warm=False
                    raise
                if seq==0 and attempt==0:
                    self._warm=False
                    await asyncio.wait_for(asyncio.to_thread(self.warmup),timeout=40)
                else:
                    await asyncio.sleep(.15*(attempt+1))

# The CPU worker may be asleep, then load and verify a 77 MB archive. This
# budget applies BEFORE the paid voice session opens, never to turn time.
PREPARE_WARMUP_SECONDS=210
WARMUP_PROGRESS={"starting":10,"files":15,"model":22,"inference":32,"retry":10}

async def wait_for_rvc(client,seconds,progress=None,*,clock=None,sleep=asyncio.sleep):
    """Retry transient wake/transport errors within a single monotonic budget."""
    now=clock or asyncio.get_running_loop().time
    start=now()
    last_update=start
    reported=10
    attempt=0
    while (remaining:=seconds-(now()-start))>0:
        attempt+=1
        try:
            stage=await asyncio.wait_for(asyncio.to_thread(client.poll_warmup),
                                         timeout=min(remaining,7))
        except (OSError,http.client.HTTPException,TimeoutError):
            stage="starting"
        except RuntimeError as exc:
            if str(exc) not in ("RVC HTTP 408","RVC HTTP 429","RVC HTTP 500",
                                "RVC HTTP 502","RVC HTTP 503","RVC HTTP 504"):
                raise
            stage="retry"
        if stage=="ready":
            return True
        percent=max(reported,WARMUP_PROGRESS.get(stage,10))
        if progress and (percent>reported or now()-last_update>=7):
            await progress(percent)
            reported=percent
            last_update=now()
        await sleep(max(0,min(.5*attempt,2.5,seconds-(now()-start))))
    return False

def frame_chunks(data,rate,make_frame):
    size=rate//50*2
    for i in range(0,len(data),size):
        yield make_frame(data[i:i+size],rate)

async def convert_audio(frames,request,make_frame,logger,*,close_stream=None,fallback_factory=None,strict=False,fast_playout=False,block_ms=None):
    stream=uuid.uuid4().hex
    try:
        output=_convert_audio(frames,request,make_frame,logger,stream,fallback_factory,strict,block_ms)
        # Strict learned-voice playback uses an independent conversion task.
        # SDK playout no longer stalls the next HTTP request.
        if strict or fast_playout:
            output=_prefetch_playout(output, **({"target_seconds":(.60 if block_ms==640 else min(0.35,(block_ms or BLOCK_MS)/1600)),"startup_wait":(.5 if block_ms==640 else min(0.25,(block_ms or BLOCK_MS)/1600))} if fast_playout else {}))
        try:
            async for frame in output:
                yield frame
        finally:
            await output.aclose()
    finally:
        if close_stream is not None:
            await close_stream(stream)

async def _prefetch_playout(frames, target_seconds=1.2, startup_wait=1.25):
    """Bounded producer/consumer with a little converted-audio lookahead.
    Short utterances play as soon as the producer finishes. Cancellation
    drops all pending frames, including on conversational interruption."""
    queue=asyncio.Queue(maxsize=160)  # at most 3.2 seconds of 20 ms frames
    done=object()
    failure=None
    async def produce():
        nonlocal failure
        try:
            async for frame in frames:
                await queue.put(frame)
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            failure=exc
        await queue.put(done)
    producer=asyncio.create_task(produce())
    try:
        first=await queue.get()
        if first is done:
            if failure: raise failure
            return
        pending=[first]
        duration=first.samples_per_channel/first.sample_rate
        deadline=asyncio.get_running_loop().time()+startup_wait
        ended=False
        while duration<target_seconds:
            remaining=deadline-asyncio.get_running_loop().time()
            if remaining<=0: break
            try:
                frame=await asyncio.wait_for(queue.get(),remaining)
            except asyncio.TimeoutError:
                break
            if frame is done:
                ended=True
                break
            pending.append(frame)
            duration+=frame.samples_per_channel/frame.sample_rate
        for frame in pending:
            yield frame
        while not ended:
            frame=await queue.get()
            if frame is done: break
            yield frame
        if failure: raise failure
    finally:
        producer.cancel()
        await asyncio.gather(producer,return_exceptions=True)
        await frames.aclose()

async def _convert_audio(frames,request,make_frame,logger,stream,fallback_factory,strict,block_ms):
    """For mono streams, consume bounded 800 ms chunks; keep all not-yet-played raw PCM.
    Cancelled generators never flush old speech. Any transport error preserves pending
    source audio and disables conversion for the rest of that utterance.
    """
    if block_ms is not None and block_ms not in BLOCKS:
        raise ValueError("Invalid negotiated frame duration")
    def size_for(seq):
        ms=block_ms or BLOCK_MS
        if seq==0 and block_ms is not None:
            ms=min(ms,320)
        return rate*ms//1000*2
    pending=bytearray()
    incoming=bytearray()
    rate=None
    seq=0
    bypass=False
    fallback_processor=None
    def fallback(data,sample_rate,channels=1):
        nonlocal fallback_processor
        if strict:
            return bytes(len(data))
        if fallback_factory is None:
            return data
        try:
            if fallback_processor is None or (fallback_processor.sample_rate,fallback_processor.channels)!=(sample_rate,channels):
                fallback_processor=fallback_factory(sample_rate,channels)
            return fallback_processor.process(data)
        except Exception:
            return data
    async def submit(block):
        nonlocal seq
        data=await request(stream,seq,rate,block)
        if len(data)!=len(block):
            raise ValueError("RVC output size changed")
        if seq==0:
            data=data[rate*DELAY_MS//1000*2:]
        seq+=1
        count=min(len(data),len(pending))
        data=data[:count]
        del pending[:count]
        return data
    async for frame in frames:
        if bypass:
            if strict:
                if frame.num_channels==1:
                    yield make_frame(bytes(len(frame.data)),frame.sample_rate)
                continue
            if fallback_factory is not None and frame.num_channels==1:
                yield make_frame(fallback(bytes(frame.data),frame.sample_rate),frame.sample_rate)
            else:
                yield frame
            continue
        if frame.num_channels!=1 or frame.sample_rate not in RATES or (rate is not None and rate!=frame.sample_rate):
            if pending:
                for output in frame_chunks(fallback(bytes(pending),rate),rate,make_frame):
                    yield output
            pending.clear()
            incoming.clear()
            bypass=True
            if strict:
                logger.error("SCRUM-71 RVC strict: invalid input format; no unconverted audio emitted")
                if frame.num_channels==1:
                    yield make_frame(bytes(len(frame.data)),frame.sample_rate)
            else:
                yield frame
            continue
        rate=frame.sample_rate
        raw=bytes(frame.data)
        if len(raw)!=frame.samples_per_channel*2:
            if pending:
                for output in frame_chunks(fallback(bytes(pending),rate),rate,make_frame):
                    yield output
            pending.clear()
            incoming.clear()
            bypass=True
            if strict:
                logger.error("SCRUM-71 RVC strict: invalid input format; no unconverted audio emitted")
                if frame.num_channels==1:
                    yield make_frame(bytes(len(frame.data)),frame.sample_rate)
            else:
                yield frame
            continue
        pending.extend(raw)
        incoming.extend(raw)
        try:
            while len(incoming)>=(size:=size_for(seq)):
                block=bytes(incoming[:size])
                del incoming[:size]
                converted=await submit(block)
                if seq==1:
                    logger.info("SCRUM-71 RVC converted PCM for LiveKit")
                for output in frame_chunks(converted,rate,make_frame):
                    yield output
        except Exception as exc:
            logger.warning("SCRUM-71 RVC %s: %s","muted failed utterance (retry next)" if strict else "fallback",str(exc))
            bypass=True
            for output in frame_chunks(fallback(bytes(pending),rate),rate,make_frame):
                yield output
            pending.clear()
            incoming.clear()
    if bypass or not pending or rate is None:
        return
    size=rate*BLOCK_MS//1000*2
    try:
        # Flush delayed tail using zeros; never emit the padding itself.
        for _ in range(2):
            if not pending:
                break
            if block_ms is not None:
                required=len(pending)+(0 if seq else rate*DELAY_MS//1000*2)
                size=next((rate*ms//1000*2 for ms in BLOCKS if rate*ms//1000*2>=required),
                          rate*BLOCK_MS//1000*2)
            block=bytes(incoming).ljust(size,b"\x00")
            incoming.clear()
            converted=await submit(block)
            for output in frame_chunks(converted,rate,make_frame):
                yield output
        if pending:
            raise ValueError("Unflushed PCM")
    except Exception as exc:
        logger.warning("SCRUM-71 RVC tail %s: %s","muted (retry next)" if strict else "fallback",str(exc))
        for output in frame_chunks(fallback(bytes(pending),rate),rate,make_frame):
            yield output

