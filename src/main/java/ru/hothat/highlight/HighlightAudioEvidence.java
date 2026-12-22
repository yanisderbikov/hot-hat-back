package ru.hothat.highlight;

import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Verify the actual encoded sound before the edit, not just the canvas metadata. */
final class HighlightAudioEvidence {
    record Evidence(double score, int peakMs, double voicedFraction, double rhythmicFraction,String cells) {
        Evidence(double score,int peakMs,double voicedFraction,double rhythmicFraction){this(score,peakMs,voicedFraction,rhythmicFraction,"");}
        double combine(double client) {
            // The client observes individual microphones. Encoded audio also
            // contains public SFX: never identify those as laughter by volume.
            if(score<8) return Math.min(14,client*.22+score);
            return Math.min(100,client*.78+score*.38);
        }
    }
    static Evidence inspect(Path source) {
        Path pcm=null;
        try {
            pcm=Files.createTempFile(source.getParent(),"audio-", ".pcm");
            Process process=new ProcessBuilder("ffmpeg","-nostdin","-v","error","-threads","1","-i",source.toString(),
                    "-vn","-t","7","-ac","1","-ar","8000","-f","s16le","-y",pcm.toString())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            if(!process.waitFor(5,TimeUnit.SECONDS)){process.destroyForcibly();return new Evidence(0,0,0,0);}
            if(process.exitValue()!=0)return new Evidence(0,0,0,0);
            return analyze(Files.readAllBytes(pcm));
        } catch(Exception ignored){return new Evidence(0,0,0,0);}
        finally{if(pcm!=null)try{Files.deleteIfExists(pcm);}catch(Exception ignored){}}
    }
    static Evidence analyze(byte[] bytes) {
        ShortBuffer pcm=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        StringBuilder envelope=new StringBuilder();
        final int block=400;
        double max=0,sum=0,previous=0;int active=0,n=0,peak=0,lastOnset=-100,quiet=0,rhythm=0,surprise=0;
        while(pcm.remaining()>=block){
            double sumSq=0;for(int i=0;i<block;i++){double x=pcm.get()/32768.0;sumSq+=x*x;}
            double rms=Math.sqrt(sumSq/block);
            boolean sound=rms>.009;
            if(n<140)envelope.append(rms>.006?'1':'0');
            double loud=Math.min(1,Math.max(0,(20*Math.log10(Math.max(.0001,rms))+41)/29));
            if(sound){active++;sum+=loud;}
            if(sound&&rms>Math.max(.014,previous*1.6)&&n-lastOnset>=2){
                int gap=n-lastOnset;if(gap>=2&&gap<=11)rhythm++;
                if(quiet>=8)surprise++;
                lastOnset=n;
            }
            quiet=sound?0:quiet+1;
            double value=sound?loud+(n-lastOnset<=3?.12:0):0;
            if(value>max){max=value;peak=n*50;}
            previous=previous*.56+rms*.44;n++;
        }
        if(n==0||active==0)return new Evidence(0,0,0,0,envelope.toString());
        double coverage=active/(double)n,beat=Math.min(1,rhythm/7.0);
        double score=Math.min(100,Math.min(1,max)*39+sum/n*30+coverage*19+beat*10+Math.min(5,surprise*2));
        return new Evidence(score,peak,coverage,beat,envelope.toString());
    }
}
