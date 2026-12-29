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
    @Test void interruptedGameProducesFortyFiveSecondMp4WithPortraitAlternative() throws Exception {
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
    @Test void missingCameraStillGetsAFullHdTable() throws Exception{
        byte[] board=HighlightFinale.board(List.of(java.util.Map.of("team_name","Искры","place",1,"score",17)));
        assertArrayEquals(board,HighlightFinale.jpeg(java.util.Base64.getEncoder().encodeToString(board)));
        assertNull(HighlightFinale.board(List.of()));
    }
    @Test void awardPhotoFollowsCompleteDialogueAndNeverEntersRanking(){
        var source=new HighlightEdit.Source(dir.resolve("game.webm"),"0:500:210",5,40,600,100,5100);
        var photo=dir.resolve("award.jpg");
        var shots=HighlightMontage.plan(java.util.Collections.nCopies(6,source),photo);
        assertEquals(45000,shots.stream().mapToInt(HighlightEdit.Shot::ms).sum());
        assertEquals(2800,shots.get(shots.size()-1).ms());
        assertEquals(photo,shots.get(shots.size()-1).source().path());
        assertTrue(shots.subList(0,6).stream().allMatch(s->s.source().equals(source)));
        assertTrue(HighlightMontage.plan(List.of(source),null).stream().noneMatch(s->s.source().path().equals(photo)));
    }
    @Test void fullSceneIsNeverSpedUpShortenedOrRepeated(){
        var scene=new HighlightEdit.Source(dir.resolve("full.mp4"),"0:960:540",0,0,0,0,10000,true);
        var shortShot=new HighlightEdit.Source(dir.resolve("game.webm"),"",0,0,0,0,4100);
        for(boolean photo:List.of(false,true)){
            var plan=HighlightMontage.plan(List.of(shortShot,scene,shortShot),photo?dir.resolve("end.jpg"):null);
            assertEquals(45000,plan.stream().mapToInt(HighlightEdit.Shot::ms).sum());
            assertEquals(List.of(new HighlightEdit.Shot(scene,10000,false)),
                plan.stream().filter(s->s.source().fullScene()).toList());
        }
    }
    @Test void rejectsInvalidOrOversizePhotosBeforeDecoding() throws Exception {
        assertNull(HighlightFinale.jpeg(null));
        assertNull(HighlightFinale.jpeg("!".repeat(400)));
        assertNull(HighlightFinale.jpeg("A".repeat(1_000_001)));
        for(int w:new int[]{80,1920}){
            var bytes=new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(w,1080,1),"jpg",bytes);
            byte[] actual=HighlightFinale.jpeg(java.util.Base64.getEncoder().encodeToString(bytes.toByteArray()));
            if(w==1920)assertArrayEquals(bytes.toByteArray(),actual);else assertNull(actual);
        }
    }
    @Test void awardIsTheClosingImageInTheMasterPreviewAndPortrait()throws Exception {
        try{assumeTrue(new ProcessBuilder("ffmpeg","-version").start().waitFor(5,TimeUnit.SECONDS));}
        catch(java.io.IOException e){assumeTrue(false,"FFmpeg not installed");}
        Path still=dir.resolve("awards.jpg"),video=dir.resolve("game.webm");
        HighlightMontage.run(dir,"-f","lavfi","-i","color=red:size=1920x1080","-frames:v","1","-threads","1",still.toString());
        HighlightMontage.run(dir,"-f","lavfi","-i","color=blue:size=320x180","-t","5","-c:v","libvpx","-threads","1",video.toString());
        var source=new HighlightEdit.Source(video,"0:400:400",10,50,100,0,5000);
        Path scene=dir.resolve("scene.mp4");
        HighlightMontage.run(dir,"-f","lavfi","-i","color=green:size=320x180:rate=25","-f","lavfi","-i","sine=frequency=255","-t","10","-c:v","libx264","-threads","1","-c:a","aac",scene.toString());
        var clips=new java.util.ArrayList<>(java.util.Collections.nCopies(7,source));
        clips.add(1,new HighlightEdit.Source(scene,"0:960:540",0,0,0,0,10000,true));
        var edit=HighlightMontage.createEdited(dir,clips,still);
        assertTrue(HighlightMontage.screening(dir,edit.video()).length>0);
        // The full scene starts right after the speed-adjusted opening. Sample both ends.
        var planned=HighlightMontage.plan(clips,still);
        assertEquals(10000,planned.get(1).ms());
        double start=planned.get(0).ms()/1000.0;
        for(String time:List.of(Double.toString(start+.15),Double.toString(start+9.85))){
            Path key=dir.resolve("scene-check.png");
            HighlightMontage.run(dir,"-ss",time,"-i",edit.video().toString(),"-frames:v","1","-vf","crop=16:16","-threads","1",key.toString());
            var color=new java.awt.Color(javax.imageio.ImageIO.read(key.toFile()).getRGB(8,8));
            assertTrue(color.getGreen()>90&&color.getBlue()<35);
        }
        Path portrait=HighlightMontage.vertical(dir,edit.video(),edit.focusTrack(),true);
        for(Path movie:List.of(edit.video(),dir.resolve("screening.mp4"),portrait)){
            boolean tall=movie.equals(portrait),screen=movie.getFileName().toString().equals("screening.mp4");
            verify(movie,tall?1080:screen?768:1920,tall?1920:screen?432:1080);
            Path frame=dir.resolve("last.png");
            HighlightMontage.run(dir,"-ss","44.92","-i",movie.toString(),"-frames:v","1","-vf","crop=16:16","-threads","1",frame.toString());
            var color=new java.awt.Color(javax.imageio.ImageIO.read(frame.toFile()).getRGB(8,8));
            assertTrue(color.getRed()>220&&color.getBlue()<30);
        }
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
        assertEquals(45.0,duration,0.05,out);
    }
}
