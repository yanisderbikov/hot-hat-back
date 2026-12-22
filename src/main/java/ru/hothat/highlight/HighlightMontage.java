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
        if(inputs.isEmpty())throw new IOException("No decodable gameplay footage");
        // When the browser already encoded compatible H.264/AAC Full HD
        // with the HOT-HAT logo, splice packets without a second encode.
        if(inputs.size()>=MAX_SEGMENTS&&inputs.stream().limit(MAX_SEGMENTS).allMatch(p->p.getFileName().toString().endsWith(".branded.mp4"))){
            try{return remux(dir,inputs.stream().limit(MAX_SEGMENTS).toList());}catch(IOException ignored){}
        }
        try{return assembleOnce(dir,inputs);}
        catch(IOException e){return assembleFallback(dir,inputs);}
    }
    private static String probe(Path source,String entries)throws Exception {
        Process p=new ProcessBuilder("ffprobe","-v","error","-protocol_whitelist","file,pipe","-show_entries",entries,"-of","default=noprint_wrappers=1",source.toString()).redirectErrorStream(true).start();
        if(!p.waitFor(5,TimeUnit.SECONDS)){p.destroyForcibly();throw new IOException("Probe timed out");}
        String out=new String(p.getInputStream().readAllBytes());
        if(p.exitValue()!=0)throw new IOException("Probe failed");
        return out;
    }
    private static Path remux(Path dir,List<Path> inputs)throws Exception {
        String signature=null;StringBuilder list=new StringBuilder();
        for(Path source:inputs){
            String spec=probe(source,"stream=codec_name,profile,width,height,pix_fmt,sample_rate,channels,time_base");
            if(!spec.contains("codec_name=h264")||!spec.contains("codec_name=aac")||!spec.contains("width=1920")||!spec.contains("height=1080")||!spec.contains("pix_fmt=yuv420p"))
                throw new IOException("Incompatible media");
            if(signature!=null&&!signature.equals(spec))throw new IOException("Different formats");
            signature=spec;
            String duration=probe(source,"format=duration");
            double seconds;
            try{seconds=Double.parseDouble(duration.trim().substring("duration=".length()));}catch(Exception e){throw new IOException("Invalid duration");}
            if(seconds<4.99)throw new IOException("Short source");
            list.append("file '").append(source.getFileName()).append("'\ninpoint 0\noutpoint 5\nduration 5\n");
        }
        Path playlist=dir.resolve("fast-concat.txt");Files.writeString(playlist,list);
        Path output=dir.resolve("clip.mp4");
        run(dir,"-f","concat","-safe","0","-i",playlist.toString(),"-map","0:v:0","-map","0:a:0","-c","copy","-t","30","-movflags","+faststart",output.toString());
        String duration=probe(output,"format=duration");
        try{if(Math.abs(Double.parseDouble(duration.trim().substring("duration=".length()))-30)>.05)throw new IOException("Duration mismatch");}
        catch(NumberFormatException e){throw new IOException("Invalid output duration");}
        return output;
    }
    private static Path assembleOnce(Path dir,List<Path> inputs)throws Exception {
        List<Path> sources=inputs.stream().limit(MAX_SEGMENTS).toList();
        List<String> args=new ArrayList<>();
        StringBuilder graph=new StringBuilder(), concat=new StringBuilder();
        Map<Path,Boolean> audioTracks=new HashMap<>();
        for(int i=0;i<MAX_SEGMENTS;i++){
            Path source=sources.get(i%sources.size());
            // Repeat actual moving footage for extremely short games, not a still image.
            args.addAll(List.of("-threads","1","-protocol_whitelist","file,pipe","-stream_loop","-1","-i",source.toString()));
            String v="["+i+":v]scale="+WIDTH+":"+HEIGHT+":force_original_aspect_ratio=decrease:flags=bilinear,pad="+WIDTH+":"+HEIGHT+":(ow-iw)/2:(oh-ih)/2,fps="+FPS+",setsar=1,tpad=stop_mode=clone:stop_duration=5,trim=duration=5,setpts=PTS-STARTPTS";
            if(i>=sources.size()&&Files.isRegularFile(Path.of(FONT)))v+=",drawtext=fontfile="+FONT+":text=ПОВТОР:fontsize=32:fontcolor=white:box=1:boxcolor=black@0.65:boxborderw=10:x=32:y=32";
            graph.append(v).append("[v").append(i).append("];");
            Boolean audio=audioTracks.get(source);
            if(audio==null){audio=hasAudio(source);audioTracks.put(source,audio);}
            if(audio)graph.append("[").append(i).append(":a]aresample=48000,aformat=sample_fmts=fltp:channel_layouts=stereo,apad,atrim=duration=5,asetpts=PTS-STARTPTS");
            else graph.append("anullsrc=r=48000:cl=stereo,atrim=duration=5,asetpts=PTS-STARTPTS");
            graph.append("[a").append(i).append("];");
            concat.append("[v").append(i).append("][a").append(i).append("]");
        }
        args.addAll(List.of("-i",logo(dir).toString()));
        graph.append(concat).append("concat=n=6:v=1:a=1[scene][sound];[6:v]scale=140:-1[brand];[scene][brand]overlay=W-w-30:H-h-30:format=auto[v]");
        Path output=dir.resolve("clip.mp4");
        args.addAll(List.of("-filter_complex",graph.toString(),"-map","[v]","-map","[sound]","-t","30"));
        // One encode instead of six encodes plus a second full-length encode.
        args.addAll(videoOptions("21","5500k","11000k"));
        args.addAll(List.of("-c:a","aac","-b:a","128k","-movflags","+faststart",output.toString()));
        run(dir,args.toArray(String[]::new));return output;
    }
    private static Path assembleFallback(Path dir,List<Path> inputs)throws Exception {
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
