package ru.hothat.highlight;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.List;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class HighlightMontageTest {
    @TempDir Path dir;
    @Test void interruptedGameProducesThirtySecondMp4WithPortraitAlternative() throws Exception {
        try { Process check=new ProcessBuilder("ffmpeg","-version").redirectErrorStream(true).start();
            assumeTrue(check.waitFor(5,TimeUnit.SECONDS)&&check.exitValue()==0);
        } catch (java.io.IOException e) { assumeTrue(false,"FFmpeg not installed"); }
        Path source=dir.resolve("sample.webm");
        HighlightMontage.run(dir,"-f","lavfi","-i","testsrc2=size=320x180:rate=18","-t","1.5","-c:v","libvpx","-threads","1",source.toString());
        Path output=HighlightMontage.create(dir,List.of(source));
        assertTrue(Files.size(output)>1000);
        verify(output,1920,1080);
        Path portrait=HighlightMontage.vertical(dir,output);
        verify(portrait,1080,1920);
    }
    private static void verify(Path file,int width,int height)throws Exception {
        Process p=new ProcessBuilder("ffprobe","-v","error","-select_streams","v:0","-show_entries","stream=width,height,r_frame_rate:format=duration","-of","default=noprint_wrappers=1",file.toString()).redirectErrorStream(true).start();
        assertTrue(p.waitFor(10,TimeUnit.SECONDS));
        String out=new String(p.getInputStream().readAllBytes());
        assertEquals(0,p.exitValue(),out);
        assertTrue(out.contains("width="+width),out);
        assertTrue(out.contains("height="+height),out);
        assertTrue(out.contains("r_frame_rate=30/1"),out);
        double duration=Double.parseDouble(out.lines().filter(l->l.startsWith("duration=")).findFirst().orElseThrow().substring(9));
        assertEquals(30.0,duration,0.05,out);
    }
}
