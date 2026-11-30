"""SCRUM-71: bounded streaming synthetic voice effect (NOT an RVC model).

Runs in the existing GPT-Live worker, before LiveKit publishes the actual
room audio. No audio service, network call, recording, or model downloads.
State belongs to one utterance; samples and channel count are preserved.
"""
from array import array
from math import cos, exp, pi, tanh
from sys import byteorder

class ParodyPCM:
    def __init__(self, sample_rate: int, channels: int, ratio: float = .88):
        if not 8000 <= sample_rate <= 96000 or not 1 <= channels <= 2:
            raise ValueError("unsupported PCM format")
        self.sample_rate, self.channels = sample_rate, channels
        self.ratio = max(.75, min(1.12, ratio))
        self.sweep = max(128, round(sample_rate * .032))
        self.minimum = max(16, round(sample_rate * .004))
        self.size = self.sweep + self.minimum + 4
        self.rings = [[0.0] * self.size for _ in range(channels)]
        self.position = 0
        self.phase = 0.0
        self.count = 0
        self.bass = [0.0] * channels
        self.mid = [0.0] * channels
        self.low = [0.0] * channels
        self.dc = [0.0] * channels
        self.env = [0.0] * channels
        self.a_bass = 1-exp(-2*pi*190/sample_rate)
        self.a_mid = 1-exp(-2*pi*1450/sample_rate)
        self.a_low = 1-exp(-2*pi*7500/sample_rate)
        self.a_dc = 1-exp(-2*pi*85/sample_rate)
        self.attack = 1-exp(-1/(.004*sample_rate))
        self.release = 1-exp(-1/(.095*sample_rate))

    def _read(self, ring, delay):
        p = self.position-delay
        i = int(p//1)
        f = p-i
        return ring[i % self.size]*(1-f) + ring[(i+1) % self.size]*f

    def process(self, data: bytes) -> bytes:
        if len(data) % (2*self.channels):
            raise ValueError("unaligned PCM")
        pcm = array("h")
        pcm.frombytes(data)
        if byteorder != "little":
            pcm.byteswap()
        # No per-frame pitch reinitialization, queue or truncation.
        # Short dry startup fades into the delay taps rather than muting the
        # beginning of each utterance.
        for i in range(0,len(pcm),self.channels):
            p = self.phase
            q = (p+.5)%1
            direction = 1 if self.ratio < 1 else -1
            a = self.minimum + (p if direction==1 else 1-p)*self.sweep
            b = self.minimum + (q if direction==1 else 1-q)*self.sweep
            w = .5-.5*cos(2*pi*p)
            wet = min(1.0, max(0.0,(self.count-self.size)/self.sweep))
            for ch in range(self.channels):
                x = pcm[i+ch]/32768
                ring = self.rings[ch]
                ring[self.position] = x
                y = self._read(ring,a)*w+self._read(ring,b)*(1-w)
                y = x*(1-wet)+y*wet
                self.dc[ch] += self.a_dc*(y-self.dc[ch])
                y -= self.dc[ch]
                self.bass[ch] += self.a_bass*(y-self.bass[ch])
                self.mid[ch] += self.a_mid*(y-self.mid[ch])
                y += .24*self.bass[ch]+.18*(self.mid[ch]-self.bass[ch])
                self.low[ch] += self.a_low*(y-self.low[ch])
                y = self.low[ch]
                self.env[ch] += (self.attack if abs(y)>self.env[ch] else self.release)*(abs(y)-self.env[ch])
                gain = min(1.0,(.27/max(.27,self.env[ch]))**.5)
                y = tanh(y*gain*1.13)*.92
                pcm[i+ch] = max(-32768,min(32767,round(y*32767)))
            self.position=(self.position+1)%self.size
            self.phase=(p+abs(1-self.ratio)/self.sweep)%1
            self.count+=1
        if byteorder != "little":
            pcm.byteswap()
        return pcm.tobytes()
