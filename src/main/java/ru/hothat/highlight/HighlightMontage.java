package ru.hothat.highlight;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** CPU-bounded Full HD montage, preserving the actual recorded game scene. */
final class HighlightMontage {
    static final int LENGTH=30, SEGMENT=5, MAX_SEGMENTS=6, WIDTH=1920, HEIGHT=1080, FPS=30;
    private static final String FONT="/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf";

    static void run(Path dir,String... args)throws Exception {
        List<String> command=new ArrayList<>(List.of("ffmpeg","-nostdin","-hide_banner","-loglevel","error","-y","-filter_threads","1","-filter_complex_threads","1"));
        command.addAll(List.of(args));
        Path log=dir.resolve("ffmpeg.log");
        Process p=new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        if(!p.waitFor(120,TimeUnit.SECONDS)){p.destroyForcibly();throw new IOException("FFmpeg timeout");}
        if(p.exitValue()!=0){String details=Files.readString(log);throw new IOException("FFmpeg failed: "+details.substring(0,Math.min(details.length(),1500)));}
    }

    static boolean hasAudio(Path source)throws Exception {
        Process p=new ProcessBuilder("ffprobe","-v","error","-protocol_whitelist","file,pipe","-select_streams","a:0","-show_entries","stream=index","-of","csv=p=0",source.toString()).redirectErrorStream(true).start();
        if(!p.waitFor(8,TimeUnit.SECONDS)){p.destroyForcibly();return false;}
        return p.exitValue()==0&&!new String(p.getInputStream().readAllBytes()).trim().isEmpty();
    }
    private static Path logo(Path dir)throws IOException {
        Path logo=dir.resolve("hot-hat-logo.png");
        if(!Files.exists(logo)){
            try(InputStream source=HighlightMontage.class.getResourceAsStream("/highlight/logo.png")){
                if(source==null)throw new IOException("HOT-HAT logo asset missing");
                Files.copy(source,logo);
            }
        }
        return logo;
    }
    private static List<String> videoOptions(String crf,String maxrate,String bufsize){
        return List.of("-c:v","libx264","-preset","veryfast","-crf",crf,"-maxrate",maxrate,"-bufsize",bufsize,
                "-pix_fmt","yuv420p","-threads","1");
    }
    private static void encodePart(Path dir,Path source,Path part,boolean replay)throws Exception{
        boolean audio=hasAudio(source);
        List<String> args=new ArrayList<>(List.of("-threads","1","-protocol_whitelist","file,pipe","-stream_loop","-1","-i",source.toString()));
        if(!audio)args.addAll(List.of("-f","lavfi","-i","anullsrc=r=48000:cl=stereo"));
        String video="scale="+WIDTH+":"+HEIGHT+":force_original_aspect_ratio=decrease:flags=lanczos,pad="+WIDTH+":"+HEIGHT+":(ow-iw)/2:(oh-ih)/2,fps="+FPS+",setsar=1,tpad=stop_mode=clone:stop_duration=5,trim=duration=5,setpts=PTS-STARTPTS";
        if(replay&&Files.isRegularFile(Path.of(FONT)))video+=",drawtext=fontfile="+FONT+":text=ПОВТОР:fontsize=32:fontcolor=white:box=1:boxcolor=black@0.65:boxborderw=10:x=32:y=32";
        args.addAll(List.of("-map","0:v:0","-map",audio?"0:a:0":"1:a:0","-vf",video,"-af","aresample=48000,apad,atrim=duration=5,asetpts=PTS-STARTPTS","-t","5"));
        args.addAll(videoOptions("20","5500k","11000k"));
        args.addAll(List.of("-c:a","aac","-b:a","128k","-ac","2","-ar","48000",part.toString()));
        run(dir,args.toArray(String[]::new));
    }
    static Path create(Path dir,List<Path> inputs)throws Exception {
        List<Path> parts=new ArrayList<>();
        for(Path source:inputs.stream().limit(MAX_SEGMENTS).toList()){
            Path part=dir.resolve("part-"+parts.size()+".mp4");
            try{encodePart(dir,source,part,false);parts.add(part);}
            catch(IOException e){Files.deleteIfExists(part);}
        }
        if(parts.isEmpty())throw new IOException("No decodable gameplay footage");
        // Very short games still use real gameplay, not a static logo filler.
        List<Path> originals=List.copyOf(parts);
        Map<Path,Path> replays=new HashMap<>();
        while(parts.size()<MAX_SEGMENTS){
            Path source=originals.get((parts.size()-originals.size())%originals.size());
            Path replay=replays.get(source);
            if(replay==null){
                replay=dir.resolve("replay-"+parts.size()+".mp4");
                encodePart(dir,source,replay,true);replays.put(source,replay);
            }
            parts.add(replay);
        }
        Path list=dir.resolve("concat.txt");
        Files.writeString(list,String.join("\n",parts.stream().map(p->"file '"+p.getFileName()+"'\nduration 5").toList())+"\n");
        Path output=dir.resolve("clip.mp4");
        List<String> args=new ArrayList<>(List.of("-f","concat","-safe","0","-i",list.toString(),"-i",logo(dir).toString(),
                "-filter_complex","[0:v]fps=30,tpad=stop_mode=clone:stop_duration=1,trim=duration=30,setpts=PTS-STARTPTS[scene];[1:v]scale=140:-1[brand];[scene][brand]overlay=W-w-30:H-h-30:format=auto[v]",
                "-map","[v]","-map","0:a:0","-af","aresample=48000,apad,atrim=duration=30,asetpts=PTS-STARTPTS","-t","30"));
        args.addAll(videoOptions("22","5000k","10000k"));
        args.addAll(List.of("-c:a","aac","-b:a","128k","-movflags","+faststart",output.toString()));
        run(dir,args.toArray(String[]::new));
        return output;
    }
    static Path vertical(Path dir,Path source)throws Exception {
        Path out=dir.resolve("portrait.mp4");
        // No crop of the GAME: all teams, word, timer and arsenal remain visible.
        List<String> args=new ArrayList<>(List.of("-threads","1","-i",source.toString(),"-filter_complex",
                "[0:v]split=2[bg][fg];[bg]scale=270:480:force_original_aspect_ratio=increase,crop=270:480,boxblur=18:3,scale=1080:1920,eq=brightness=-0.12:saturation=0.72[b];[fg]scale=1080:-2:flags=lanczos[f];[b][f]overlay=(W-w)/2:(H-h)/2,setsar=1,fps=30[v]",
                "-map","[v]","-map","0:a:0","-t","30"));
        args.addAll(videoOptions("22","4500k","9000k"));
        args.addAll(List.of("-c:a","aac","-b:a","128k","-movflags","+faststart",out.toString()));
        run(dir,args.toArray(String[]::new));return out;
    }
}
