package ru.hothat.testbot.usecase;
import static org.junit.jupiter.api.Assertions.*;
import java.io.*;
import javax.sound.sampled.*;
import org.junit.jupiter.api.Test;
class NeuroGameVoiceTest {
    byte[] speech(int hz,boolean mixed)throws Exception{
        var data=new ByteArrayOutputStream();
        for(int i=0;i<24000*12;i++){
            int f=mixed&&i<48000?120:hz;
            int v=(int)((3000+1600*Math.sin(i/3000.0))*Math.sin(2*Math.PI*f*i/24000.0));
            data.write(v);data.write(v>>8);
        }
        var out=new ByteArrayOutputStream();
        var fmt=new AudioFormat(24000,16,1,true,false);
        try(var in=new AudioInputStream(new ByteArrayInputStream(data.toByteArray()),fmt,data.size()/2)){
            AudioSystem.write(in,AudioFileFormat.Type.WAVE,out);
        }
        return out.toByteArray();
    }
    @Test void removesSharedIntroAndKeepsSelectedSource()throws Exception{
        var target=speech(220,true);var copy=target.clone();var other=speech(120,false);
        var result=GameVoiceBand.isolated(target,other);
        assertEquals(44+10*48000,result.length);
        assertEquals("Kore",GameVoiceBand.guide(result));
        assertEquals("Puck",GameVoiceBand.guide(other));
        assertArrayEquals(copy,target);
    }
}
