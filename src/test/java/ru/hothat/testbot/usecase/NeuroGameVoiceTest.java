package ru.hothat.testbot.usecase;

import java.nio.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class NeuroGameVoiceTest {
    private byte[] sample(int activeTenths,boolean changing){
        int rate=24000,n=rate*12;
        var wav=ByteBuffer.allocate(44+2*n).order(ByteOrder.LITTLE_ENDIAN);
        wav.putInt(0x46464952).putInt(36+2*n).putInt(0x45564157).putInt(0x20746d66)
            .putInt(16).putShort((short)1).putShort((short)1).putInt(rate).putInt(rate*2)
            .putShort((short)2).putShort((short)16).putInt(0x61746164).putInt(n*2);
        for(int i=0;i<n;i++){
            int block=i/(rate/10);
            int level=block>=activeTenths?0:changing?600+block%5*400:900;
            wav.putShort((short)(Math.sin(i*Math.PI/60)*level));
        }
        return wav.array();
    }
    @Test void silenceClicksAndAConstantToneDoNotQualify() throws Exception{
        assertFalse(NeuroReplacementPilotService.audibleReference(sample(0,false)));
        assertFalse(NeuroReplacementPilotService.audibleReference(sample(14,true)));
        assertFalse(NeuroReplacementPilotService.audibleReference(sample(120,false)));
        assertTrue(NeuroReplacementPilotService.audibleReference(sample(95,true)));
    }
    @Test void onlyFullLengthPcmCanBeUsedAsASeparateInput(){
        var valid=sample(110,true);
        assertTrue(NeuroReplacementPilotService.validGameVoice(valid));
        assertFalse(NeuroReplacementPilotService.validGameVoice(java.util.Arrays.copyOf(valid,valid.length-2)));
        valid[22]=2;
        assertFalse(NeuroReplacementPilotService.validGameVoice(valid));
    }
}
