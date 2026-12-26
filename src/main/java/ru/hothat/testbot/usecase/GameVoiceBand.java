package ru.hothat.testbot.usecase;

import java.io.*;
import java.util.*;
import javax.sound.sampled.AudioSystem;

/** Estimate fundamental frequency only for clear voiced windows of mono PCM.
 * No speaker identity inference. Values are ephemeral. */
public final class GameVoiceBand {
    private GameVoiceBand(){}
    public static List<Integer> values(byte[] wav)throws Exception{
        var values=new ArrayList<Integer>();
        try(var in=AudioSystem.getAudioInputStream(new ByteArrayInputStream(wav))){
            var f=in.getFormat();
            if(f.getChannels()!=1||f.getSampleSizeInBits()!=16||f.isBigEndian()||f.getSampleRate()!=24000)return values;
            byte[] buf=new byte[2400];
            double[] x=new double[400];
            while(values.size()<600&&in.readNBytes(buf,0,buf.length)==buf.length){
                double mean=0;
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
}
