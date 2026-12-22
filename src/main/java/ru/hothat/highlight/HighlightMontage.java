package ru.hothat.highlight;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Small, bounded CPU-only montage. Each source is independently decodable. */
final class HighlightMontage {
    static final int LENGTH = 30, SEGMENT = 5, MAX_SEGMENTS = 6;
    private static final String FONT = "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf";

    static void run(Path dir, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "error", "-y", "-filter_threads", "1", "-filter_complex_threads", "1"));
        command.addAll(List.of(args));
        Path log = dir.resolve("ffmpeg.log");
        Process p = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        if (!p.waitFor(60, TimeUnit.SECONDS)) { p.destroyForcibly(); throw new IOException("FFmpeg timeout"); }
        if (p.exitValue() != 0) {String details=Files.readString(log);throw new IOException("FFmpeg failed: "+details.substring(0,Math.min(details.length(),1000)));}
    }

    static boolean hasAudio(Path source) throws Exception {
        Process p = new ProcessBuilder("ffprobe","-v","error","-protocol_whitelist","file,pipe","-select_streams","a:0","-show_entries","stream=index","-of","csv=p=0",source.toString()).redirectErrorStream(true).start();
        if (!p.waitFor(8, TimeUnit.SECONDS)) {p.destroyForcibly(); return false;}
        return p.exitValue() == 0 && !new String(p.getInputStream().readAllBytes()).trim().isEmpty();
    }
    private static String mark() {
        return Files.isRegularFile(Path.of(FONT)) ? ",drawtext=fontfile="+FONT+":text=HOT-HAT:fontsize=23:fontcolor=white:box=1:boxcolor=black@0.60:boxborderw=8:x=w-tw-20:y=h-th-20" : "";
    }
    private static void encode(Path dir, List<String> args, String video, String audio, int duration, Path out) throws Exception {
        args.addAll(List.of("-map","0:v:0","-map",audio,"-vf",video,"-af","aresample=48000,apad,atrim=duration="+duration,
                "-t",Integer.toString(duration),"-c:v","libx264","-preset","veryfast","-crf","27","-maxrate","900k","-bufsize","1800k",
                "-pix_fmt","yuv420p","-threads","1","-c:a","aac","-b:a","64k","-ac","2","-ar","48000","-movflags","+faststart",out.toString()));
        run(dir,args.toArray(String[]::new));
    }
    static Path create(Path dir, List<Path> inputs) throws Exception {
        List<Path> parts = new ArrayList<>();
        for (Path source : inputs.stream().limit(MAX_SEGMENTS).toList()) {
            Path part = dir.resolve("part-"+parts.size()+".mp4");
            try {
                List<String> a = new ArrayList<>(List.of("-threads","1","-protocol_whitelist","file,pipe","-i",source.toString()));
                boolean audio = hasAudio(source);
                if (!audio) a.addAll(List.of("-f","lavfi","-i","anullsrc=r=48000:cl=stereo"));
                encode(dir,a,"scale=960:540:force_original_aspect_ratio=decrease,pad=960:540:(ow-iw)/2:(oh-ih)/2,fps=20,setsar=1,tpad=stop_mode=clone:stop_duration=5,trim=duration=5,setpts=PTS-STARTPTS"+mark(),audio?"0:a:0":"1:a:0",SEGMENT,part);
                parts.add(part);
            } catch (IOException e) { Files.deleteIfExists(part); }
        }
        if (parts.isEmpty()) throw new IOException("No decodable gameplay footage");
        List<Path> originals=List.copyOf(parts);
        while(parts.size()<5) {
            Path source=originals.get((parts.size()-originals.size())%originals.size());
            Path replay=dir.resolve("replay-"+parts.size()+".mp4");
            String replayMark=Files.isRegularFile(Path.of(FONT))?",drawtext=fontfile="+FONT+":text=REPLAY:fontsize=28:fontcolor=0xffd58a:box=1:boxcolor=black@0.65:boxborderw=8:x=22:y=22":"";
            encode(dir,new ArrayList<>(List.of("-threads","1","-i",source.toString())),"scale=1060:596,crop=960:540,setsar=1,fps=20"+replayMark,"0:a:0",SEGMENT,replay);
            parts.add(replay);
        }
        int remaining = LENGTH - parts.size()*SEGMENT;
        if (remaining > 0) {
            Path part = dir.resolve("outro.mp4");
            String filter = "fps=20,setsar=1"+mark();
            if(Files.isRegularFile(Path.of(FONT))) filter += ",drawtext=fontfile="+FONT+":text=HOT-HAT:fontcolor=0xffd58a:fontsize=72:x=(w-tw)/2:y=(h-th)/2";
            encode(dir,new ArrayList<>(List.of("-f","lavfi","-i","color=c=0x242c35:s=960x540:r=20","-f","lavfi","-i","anullsrc=r=48000:cl=stereo")),filter,"1:a:0",remaining,part);
            parts.add(part);
        }
        Path list = dir.resolve("concat.txt");
        Files.writeString(list,String.join("\n",parts.stream().map(p->"file '"+p.getFileName()+"'").toList())+"\n");
        Path output=dir.resolve("clip.mp4");
        run(dir,"-f","concat","-safe","0","-i",list.toString(),"-vf","fps=20,tpad=stop_mode=clone:stop_duration=1,trim=duration=30,setpts=PTS-STARTPTS","-af","atrim=duration=30,asetpts=PTS-STARTPTS","-t","30","-c:v","libx264","-preset","veryfast","-crf","27","-maxrate","900k","-bufsize","1800k","-pix_fmt","yuv420p","-threads","1","-c:a","aac","-b:a","64k","-movflags","+faststart",output.toString());
        return output;
    }
    static Path vertical(Path dir, Path source) throws Exception {
        Path out=dir.resolve("portrait.mp4");
        run(dir,"-threads","1","-i",source.toString(),"-filter_complex",
            "[0:v]split=2[bg][fg];[bg]scale=540:960:force_original_aspect_ratio=increase,crop=540:960,boxblur=12:2[b];[fg]scale=540:-2[f];[b][f]overlay=(W-w)/2:(H-h)/2,setsar=1"+mark()+"[v]",
            "-map","[v]","-map","0:a:0","-t","30","-c:v","libx264","-preset","veryfast","-crf","28","-maxrate","850k","-bufsize","1700k","-threads","1","-pix_fmt","yuv420p","-c:a","aac","-b:a","64k","-movflags","+faststart",out.toString());
        return out;
    }
}
