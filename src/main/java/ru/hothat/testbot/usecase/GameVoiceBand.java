package ru.hothat.testbot.usecase;

import java.io.*;
import java.util.*;
import javax.sound.sampled.AudioSystem;

/** Estimate fundamental frequency only for clear voiced windows of mono PCM.
 * No speaker identity inference. Values are ephemeral. */
final class GameVoiceBand {
    private GameVoiceBand(){}
    private static List<Integer> values(byte[] wav)throws Exception{
        return values(wav,0,24*30*1000);
    }
    private static List<Integer> values(byte[] wav,int from,int length)throws Exception{
        var values=new ArrayList<Integer>();
        try(var in=AudioSystem.getAudioInputStream(new ByteArrayInputStream(wav))){
            var f=in.getFormat();
            if(f.getChannels()!=1||f.getSampleSizeInBits()!=16||f.isBigEndian()||f.getSampleRate()!=24000)return values;
            in.skipNBytes(2L*from);
            byte[] buf=new byte[2400];
            double[] x=new double[400];
            while(length>=1200&&in.readNBytes(buf,0,buf.length)==buf.length){
                length-=1200; double mean=0;
                for(int i=0;i<400;i++){
                    double sum=0;
                    for(int j=i*6;j<i*6+6;j+=2)sum+=(short)((buf[j]&255)|(buf[j+1]<<8));
                    x[i]=sum/3.0;mean+=x[i];
                }
                double energy=0;
                for(int i=0;i<400;i++){x[i]-=mean/400;energy+=x[i]*x[i];}
                if(energy<400*190*190)continue;
                double best=.59;int period=0;
                for(int lag=20;lag<=110;lag++){
                    double norm=0,product=0;
                    for(int i=0;i<400-lag;i++){
                        double a=x[i],b=x[i+lag];product+=a*b;norm+=a*a+b*b;
                    }
                    double score=2*product/norm-.0015*lag;
                    if(score>best){best=score;period=lag;}
                }
                if(period>0)values.add((int)Math.round(8000.0/period));
            }
        }
        Collections.sort(values);return values;
    }
    // Drive the prosody of the temporary TTS guide with the selected microphone.
    // The clone itself always uses the selected player's reference.
    static String guide(byte[] wav) {
        try {
            var hz=values(wav);
            if(hz.size()>=18 && hz.get(hz.size()/2)>=170)return "Kore";
        } catch(Exception unsupported) { /* legacy reference */ }
        return "Puck";
    }

    private static short[] pcm(byte[] wav)throws Exception{
        try(var in=AudioSystem.getAudioInputStream(new ByteArrayInputStream(wav))){
            var f=in.getFormat();
            if(f.getChannels()!=1||f.getSampleSizeInBits()!=16||f.isBigEndian()||f.getSampleRate()!=24000)
                throw new IOException("Unexpected game reference format");
            byte[] data=in.readNBytes(24*48000);
            var samples=new short[data.length/2];
            java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples);
            return samples;
        }
    }
    private static double[] downsample(short[] x){
        var out=new double[x.length/4];
        for(int i=0;i<out.length;i++){
            int j=i*4;
            out[i]=(x[j]+x[j+1]+x[j+2]+x[j+3])*.25;
        }
        return out;
    }

    // A match must also agree on the full waveform at the same offset.
    // VAD cuts differ, so a single time shift for the whole recording is unsafe.
    private static boolean shared(double[] x,int start,double[] y){
        double power=0;
        for(int i=0;i<600;i+=5)power+=x[start+i]*x[start+i];
        if(power<120*220*220)return false;
        for(int offset=0;offset+600<=y.length;offset+=3){
            double dot=0,energy=0;
            for(int i=0;i<600;i+=5){
                double z=y[offset+i];energy+=z*z;dot+=x[start+i]*z;
            }
            if(energy<120*160*160||dot*dot<.52*power*energy)continue;
            double xx=0,yy=0,xy=0;
            for(int i=0;i<600;i++){
                double a=x[start+i],b=y[offset+i];
                xx+=a*a;yy+=b*b;xy+=a*b;
            }
            if(xy*xy>.56*xx*yy)return true;
        }
        return false;
    }

    // Only subtract shared material. Never mix another player's PCM into the target.
    static byte[] isolated(byte[] target,byte[] other)throws Exception{
        var raw=pcm(target);var a=downsample(raw);var b=downsample(pcm(other));
        boolean[] drop=new boolean[a.length/600];
        int removed=0;
        for(int i=0;i<drop.length;i++)if(shared(a,i*600,b)){drop[i]=true;removed++;}
        if(removed==0||drop.length-removed<60)return target;
        try(var data=new ByteArrayOutputStream()){
            for(int i=0;i<drop.length;i++){
                if(drop[i])continue;
                for(int j=0;j<2400;j++){
                    int v=raw[i*2400+j];
                    if(j<96&&i>0&&drop[i-1])v=v*j/96;
                    if(j>=2304&&i+1<drop.length&&drop[i+1])v=v*(2399-j)/96;
                    data.write(v);data.write(v>>8);
                }
            }
            var buf=new ByteArrayOutputStream();
            var format=new javax.sound.sampled.AudioFormat(24000,16,1,true,false);
            try(var stream=new javax.sound.sampled.AudioInputStream(new ByteArrayInputStream(data.toByteArray()),format,data.size()/2)){
                AudioSystem.write(stream,javax.sound.sampled.AudioFileFormat.Type.WAVE,buf);
            }
            var clean=buf.toByteArray();
            return NeuroReplacementPilotService.audibleReference(clean)?clean:target;
        }
    }
}
