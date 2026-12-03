"""Streaming cleanup: band-limit rumble and suppress synthesis during input silence."""
import numpy as np
from scipy.signal import butter, sosfilt, iirnotch, tf2sos

class SpeechCleanup:
    def __init__(self, rate=40000):
        # Narrow 50 Hz notch plus a gentle high-pass. Do not notch 100 Hz
        # harmonics, which can overlap the intended male fundamental.
        notch=tf2sos(*iirnotch(50,20,fs=rate))
        self.sos=np.vstack((notch,butter(2,[78,8500],btype="bandpass",fs=rate,output="sos")))
        self.zi=np.zeros((len(self.sos),2),dtype=np.float64)
        self.gain=0.0
        self.hold=0

    def process(self,audio,reference):
        # Aligned 16 kHz source, not the synthesized pitch, controls the gate.
        # Smooth gain and hold time preserve quiet consonants and word endings.
        signal,self.zi=sosfilt(self.sos,np.asarray(audio,dtype=np.float32),zi=self.zi)
        n=len(signal)
        if not n:
            return signal.astype(np.float32)
        samples=np.asarray(reference,dtype=np.float32)
        win=320
        envelopes=[]
        for i in range(0,len(samples),win):
            part=samples[i:i+win]
            rms=float(np.sqrt(np.mean(part*part)+1e-12))
            db=20*np.log10(rms+1e-12)
            target=float(np.clip((db+54)/16,0,1))
            if target>=0.6:
                self.hold=4
            elif self.hold>0:
                self.hold-=1
                target=max(target,0.75)
            previous=self.gain
            alpha=.85 if target>previous else .40
            self.gain=previous+(target-previous)*alpha
            envelopes.append((previous,self.gain))
        if not envelopes:
            return np.zeros_like(signal,dtype=np.float32)
        edges=np.linspace(0,n,len(envelopes)+1,dtype=int)
        gain=np.empty(n,dtype=np.float32)
        for i,(a,b) in enumerate(envelopes):
            gain[edges[i]:edges[i+1]]=np.linspace(a,b,edges[i+1]-edges[i],endpoint=False,dtype=np.float32)
        return (signal*gain).astype(np.float32)
