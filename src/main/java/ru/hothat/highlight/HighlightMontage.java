package ru.hothat.highlight;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** CPU-bounded Full HD montage, preserving the actual recorded game scene. */
final class HighlightMontage {
    static final int LENGTH=HighlightEdit.TOTAL/1000, SEGMENT=5, MAX_SEGMENTS=LENGTH/SEGMENT, WIDTH=1920, HEIGHT=1080, FPS=30;
    private static final String PHOTO_AT=HighlightEdit.seconds(HighlightEdit.TOTAL-HighlightFinale.MS);
    private static final String FONT="/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf";

    static void run(Path dir,String... args)throws Exception {
        List<String> command=new ArrayList<>(List.of("ffmpeg","-nostdin","-hide_banner","-loglevel","error","-y","-filter_threads","1","-filter_complex_threads","1"));
        command.addAll(List.of(args));
        Path log=dir.resolve("ffmpeg-"+Thread.currentThread().getId()+".log");
        Process p=new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        if(!p.waitFor(120,TimeUnit.SECONDS)){p.destroyForcibly();throw new IOException("FFmpeg timeout");}
        if(p.exitValue()!=0){String details=Files.readString(log);throw new IOException("FFmpeg failed: "+details.substring(0,Math.min(details.length(),1500)));}
    }

    // A small hardware-decodable screening copy. The MP4 for download
    // and sharing never goes through this resize.
    static byte[] screening(Path dir,Path master) throws Exception {
        Path preview=dir.resolve("screening.mp4");
        if(!Files.isRegularFile(preview))run(dir,"-threads","1","-i",master.toString(),"-vf","scale=768:432:flags=fast_bilinear,setsar=1,fps=30",
                "-c:v","libx264","-pix_fmt","yuv420p","-preset","ultrafast","-threads","1",
                "-b:v","850k","-maxrate","1050k","-bufsize","1450k","-g","60","-c:a","copy",
                "-movflags","+faststart",preview.toString());
        if(Files.size(preview)>5_000_000)throw new IOException("Preview exceeds cache budget");
        return Files.readAllBytes(preview);
    }

    // Cover art is an attached picture, never a freeze frame in the timeline.
    // No display names or room metadata are burned into a shareable file.
    static Path cover(Path dir,Path master,int game,boolean portrait)throws Exception {
        Path jpg=dir.resolve("cover.jpg"),out=dir.resolve("illustrated.mp4");
        String base=portrait?"scale=540:960":"scale=960:540";
        String label=portrait?"ИГРА "+game:"ЛУЧШИЕ МОМЕНТЫ    /    ИГРА "+game;
        String art="[0:v:0]"+base+",eq=contrast=1.08:saturation=1.18,vignette=PI/4,"+
          "drawbox=x=0:y=ih-121:w=iw:h=121:color=0x151325@0.9:t=fill,"+
          "drawbox=x=0:y=ih-121:w=iw:h=5:color=0xffbb27:t=fill,"+
          "drawbox=x=0:y=ih-115:w=16:h=115:color=0xee432c:t=fill,"+
          "drawtext=fontfile="+FONT+":text=HOT-HAT:fontsize=46:fontcolor=0xffc83b:x=147:y=h-102,"+
          "drawtext=fontfile="+FONT+":text="+label+":fontsize=28:fontcolor=0xfff4d6:x=149:y=h-49[base];"+
          "[1:v:0]scale=104:-1[logo];[base][logo]overlay=29:H-h-11[v]";
        run(dir,"-threads","1","-ss","0.92","-i",master.toString(),"-i",logo(dir).toString(),"-filter_complex",art,
            "-map","[v]","-frames:v","1","-threads","1","-q:v","3",jpg.toString());
        run(dir,"-i",master.toString(),"-i",jpg.toString(),"-map","0:v:0","-map","0:a:0","-map","1:v:0",
            "-c","copy","-disposition:v:1","attached_pic","-metadata","title=HOT-HAT — Игра "+game,"-movflags","+faststart",out.toString());
        return out;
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
        return List.of("-c:v","libx264","-preset","superfast","-crf",crf,"-maxrate",maxrate,"-bufsize",bufsize,
                "-pix_fmt","yuv420p","-threads","2");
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
        return createEdited(dir,inputs.stream().map(p->new HighlightEdit.Source(p,"",0,0)).toList()).video();
    }
    static HighlightEdit.Result createEdited(Path dir,List<HighlightEdit.Source> inputs)throws Exception {
        return createEdited(dir,inputs,null);
    }
    // Reserve exactly 48 output frames. Keep each selected speech interval
    // complete and distribute the small speed change over the whole game.
    static List<HighlightEdit.Shot> plan(List<HighlightEdit.Source> inputs,Path photo){
        var shots=HighlightEdit.plan(inputs);
        if(photo==null||shots.isEmpty())return shots;
        List<HighlightEdit.Shot> result=new ArrayList<>();
        if(inputs.stream().allMatch(s->s.takeMs()>0)){
            result.addAll(HighlightEdit.conform(inputs,HighlightEdit.TOTAL-HighlightFinale.MS));
        }else{
        int frames=(HighlightEdit.TOTAL-HighlightFinale.MS)*FPS/1000;
        int elapsed=0,prior=0;
        for(var shot:shots){
            elapsed+=shot.ms();
            int end=(int)Math.round(Math.round(frames*(double)elapsed/HighlightEdit.TOTAL)*1000.0/FPS);
            var s=shot.source();
            if(s.takeMs()==0)s=new HighlightEdit.Source(s.path(),s.track(),s.hook(),s.score(),s.peakMs(),s.fromMs(),shot.ms());
            result.add(new HighlightEdit.Shot(s,end-prior,shot.replay()));
            prior=end;
        }
        }
        var still=new HighlightEdit.Source(photo,"",0,0,0,0,HighlightFinale.MS);
        result.add(new HighlightEdit.Shot(still,HighlightFinale.MS,false));
        return result;
    }
    static HighlightEdit.Result createEdited(Path dir,List<HighlightEdit.Source> inputs,Path photo)throws Exception {
        if(inputs.isEmpty())throw new IOException("No decodable gameplay footage");
        List<HighlightEdit.Shot> shots=plan(inputs,photo);
        String timeline=HighlightEdit.timeline(shots);
        // Most hardware-encoded clips can keep their original H264 frames.
        // Fit complete shots by retiming timestamps and only encoding audio.
        if(photo==null&&shots.stream().allMatch(x->!x.replay()&&x.source().fromMs()==0&&x.source().path().getFileName().toString().endsWith(".branded.mp4"))){
            try{return new HighlightEdit.Result(remux(dir,shots),timeline);}catch(IOException ignored){}
        }
        try{return new HighlightEdit.Result(assembleOnce(dir,shots,photo),timeline);}
        catch(IOException e){
            if(photo!=null||inputs.get(0).takeMs()>0){
                // Discard only an unreadable source. Do not revert a planned
                // dialogue edit to arbitrary fixed-length cuts.
                var valid=new ArrayList<HighlightEdit.Source>();
                for(var source:inputs)try{if(probe(source.path(),"stream=codec_type").contains("video"))valid.add(source);}catch(Exception ignored){}
                if(valid.isEmpty()||valid.size()==inputs.size())throw e;
                var retry=plan(valid,photo);
                return new HighlightEdit.Result(assembleOnce(dir,retry,photo),HighlightEdit.timeline(retry));
            }
            // Corrupt/incompatible inputs can make the one-pass filter fail.
            // The resilient old pass still returns gameplay, not an empty file.
            return new HighlightEdit.Result(assembleFallback(dir,inputs.stream().map(HighlightEdit.Source::path).toList()),"");
        }
    }
    private static String probe(Path source,String entries)throws Exception {
        Process p=new ProcessBuilder("ffprobe","-v","error","-protocol_whitelist","file,pipe","-show_entries",entries,"-of","default=noprint_wrappers=1",source.toString()).redirectErrorStream(true).start();
        if(!p.waitFor(5,TimeUnit.SECONDS)){p.destroyForcibly();throw new IOException("Probe timed out");}
        String out=new String(p.getInputStream().readAllBytes());
        if(p.exitValue()!=0)throw new IOException("Probe failed");
        return out;
    }
    private static Path remux(Path dir,List<HighlightEdit.Shot> shots)throws Exception {
        int total=shots.stream().mapToInt(shot->shot.source().takeMs()>0?shot.source().takeMs():shot.ms()).sum();
        if(Math.abs(total-HighlightEdit.TOTAL)>1750)throw new IOException("Large speed change");
        String signature=null;StringBuilder list=new StringBuilder();
        Map<Path,String> signatures=new HashMap<>();Map<Path,Double> durations=new HashMap<>();
        for(HighlightEdit.Shot shot:shots){
            Path source=shot.source().path();
            String spec=signatures.get(source);
            if(spec==null){spec=probe(source,"stream=codec_name,profile,width,height,pix_fmt,sample_rate,channels,time_base");signatures.put(source,spec);}
            if(!spec.contains("codec_name=h264")||!spec.contains("codec_name=aac")||!spec.contains("width=1920")||!spec.contains("height=1080")||!spec.contains("pix_fmt=yuv420p"))
                throw new IOException("Incompatible media");
            if(signature!=null&&!signature.equals(spec))throw new IOException("Different formats");
            signature=spec;
            Double seconds=durations.get(source);
            if(seconds==null){
                String duration=probe(source,"format=duration");
                try{seconds=Double.parseDouble(duration.trim().substring("duration=".length()));}catch(Exception e){throw new IOException("Invalid duration");}
                durations.put(source,seconds);
            }
            int take=shot.source().takeMs()>0?shot.source().takeMs():shot.ms();
            if(seconds<take/1000.0-.095)throw new IOException("Short source");
            String length=HighlightEdit.seconds(take);
            list.append("file '").append(source.getFileName()).append("'\ninpoint 0\noutpoint ").append(length).append("\nduration ").append(length).append("\n");
        }
        Path playlist=dir.resolve("fast-concat.txt");Files.writeString(playlist,list);
        Path output=dir.resolve("clip.mp4");
        if(total==HighlightEdit.TOTAL){
            run(dir,"-f","concat","-safe","0","-i",playlist.toString(),"-map","0:v:0","-map","0:a:0","-c","copy","-t",String.valueOf(LENGTH),"-movflags","+faststart",output.toString());
        }else{
            run(dir,"-f","concat","-safe","0","-itsscale:v",Double.toString((double)HighlightEdit.TOTAL/total),"-i",playlist.toString(),
                    "-map","0:v:0","-map","0:a:0","-c:v","copy","-af","aresample=async=1:first_pts=0,atempo="+(total/(double)HighlightEdit.TOTAL)+",apad,atrim=duration="+LENGTH+"",
                    "-c:a","aac","-b:a","128k","-t",String.valueOf(LENGTH),"-movflags","+faststart",output.toString());
        }
        String duration=probe(output,"format=duration");
        try{if(Math.abs(Double.parseDouble(duration.trim().substring("duration=".length()))-LENGTH)>.05)throw new IOException("Duration mismatch");}
        catch(NumberFormatException e){throw new IOException("Invalid output duration");}
        return output;
    }
    private static Path assembleOnce(Path dir,List<HighlightEdit.Shot> shots,Path photo)throws Exception {
        List<String> args=new ArrayList<>();
        StringBuilder graph=new StringBuilder(), concat=new StringBuilder();
        Map<Path,Boolean> audioTracks=new HashMap<>();
        for(int i=0;i<shots.size();i++){
            HighlightEdit.Shot shot=shots.get(i);Path source=shot.source().path();String length=HighlightEdit.seconds(shot.ms());
            if(source.equals(photo)){
                // Decode one JPEG, clone it on the frame grid. Never run the
                // gameplay crop, repeat label or a second watermark on it.
                args.addAll(List.of("-threads","1","-f","image2","-pattern_type","none","-framerate","30","-c:v","mjpeg","-i",source.toString()));
                graph.append("[").append(i).append(":v]format=yuv420p,setsar=1,tpad=stop_mode=clone:stop=")
                     .append(shot.ms()*FPS/1000-1).append(",setpts=PTS-STARTPTS[v").append(i).append("];")
                     .append("anullsrc=r=48000:cl=stereo,atrim=duration=").append(length).append("[a").append(i).append("];");
                concat.append("[v").append(i).append("][a").append(i).append("]");
                continue;
            }
            boolean planned=shot.source().takeMs()>0;
            String from=HighlightEdit.seconds(shot.source().fromMs());
            String take=planned?HighlightEdit.seconds(shot.source().takeMs()):length;
            double speed=planned?(double)shot.source().takeMs()/shot.ms():1;
            args.addAll(List.of("-threads","1","-protocol_whitelist","file,pipe"));
            if(!planned)args.addAll(List.of("-stream_loop","-1"));
            args.addAll(List.of("-i",source.toString()));
            String trim="start="+from+":duration="+take;
            String v="["+i+":v]trim="+trim+",setpts=(PTS-STARTPTS)/"+speed+",scale="+WIDTH+":"+HEIGHT+":force_original_aspect_ratio=decrease:flags=bilinear,pad="+WIDTH+":"+HEIGHT+":(ow-iw)/2:(oh-ih)/2,fps="+FPS+",setsar=1,tpad=stop_mode=clone:stop_duration=5,trim=duration="+length+",setpts=PTS-STARTPTS";
            if(shot.replay()&&Files.isRegularFile(Path.of(FONT)))v+=",drawtext=fontfile="+FONT+":text=ПОВТОР:fontsize=32:fontcolor=white:box=1:boxcolor=black@0.65:boxborderw=10:x=32:y=32";
            graph.append(v).append("[v").append(i).append("];");
            Boolean audio=audioTracks.get(source);
            if(audio==null){audio=hasAudio(source);audioTracks.put(source,audio);}
            if(audio){
                graph.append("[").append(i).append(":a]atrim=").append(trim).append(",asetpts=PTS-STARTPTS,aresample=48000,aformat=sample_fmts=fltp:channel_layouts=stereo");
                while(speed<.5){graph.append(",atempo=0.5");speed*=2;}
                if(speed!=1)graph.append(",atempo=").append(speed);
                graph.append(",apad,atrim=duration=").append(length).append(",afade=t=in:d=0.005,afade=t=out:d=0.008:st=").append(HighlightEdit.seconds(shot.ms()-8)).append(",asetpts=PTS-STARTPTS");
            }
            else graph.append("anullsrc=r=48000:cl=stereo,atrim=duration=").append(length).append(",asetpts=PTS-STARTPTS");
            graph.append("[a").append(i).append("];");
            concat.append("[v").append(i).append("][a").append(i).append("]");
        }
        args.addAll(List.of("-i",logo(dir).toString()));
        boolean finale=photo!=null;
        boolean alreadyBranded=shots.stream().limit(shots.size()-(finale?1:0)).allMatch(shot->shot.source().path().getFileName().toString().endsWith(".branded.mp4"));
        graph.append(concat).append("concat=n=").append(shots.size()).append(":v=1:a=1[scene][sound];");
        if(alreadyBranded)graph.append("[scene]fps=30,tpad=stop_mode=clone:stop_duration=1,trim=duration="+LENGTH+"[v]");
        else graph.append("[").append(shots.size()).append(":v]scale=140:-1[brand];[scene][brand]overlay=W-w-30:H-h-30:format=auto"+(finale?":enable='lt(t,"+PHOTO_AT+")'":"")+",fps=30,tpad=stop_mode=clone:stop_duration=1,trim=duration="+LENGTH+"[v]");
        Path output=dir.resolve("clip.mp4");
        // Decode the selected sources only once for both outputs.
        String masterGraph=graph.toString();
        int graphIndex=args.size()+1;
        args.addAll(List.of("-filter_complex",masterGraph+";[v]split[master][small];[small]scale=768:432:flags=fast_bilinear,setsar=1[screen];[sound]asplit[mainaudio][quiet]",
                "-map","[master]","-map","[mainaudio]","-t",String.valueOf(LENGTH)));
        // One encode instead of six encodes plus a second full-length encode.
        var options=new ArrayList<>(videoOptions("21","5500k","11000k"));
        if(shots.get(0).source().takeMs()>0)Collections.replaceAll(options,"superfast","ultrafast");
        args.addAll(options);
        args.addAll(List.of("-c:a","aac","-b:a","128k","-movflags","+faststart",output.toString()));
        int primary=args.size();
        Path preview=dir.resolve("screening.mp4");
        args.addAll(List.of("-map","[screen]","-map","[quiet]","-t",String.valueOf(LENGTH),"-c:v","libx264","-pix_fmt","yuv420p",
            "-preset","ultrafast","-threads","1","-b:v","850k","-maxrate","1050k","-bufsize","1450k","-g","45","-c:a","aac","-b:a","112k","-movflags","+faststart",preview.toString()));
        try{run(dir,args.toArray(String[]::new));}
        catch(IOException failed){
            Files.deleteIfExists(preview);
            args.subList(primary,args.size()).clear();
            args.set(graphIndex,masterGraph);args.set(graphIndex+2,"[v]");args.set(graphIndex+4,"[sound]");
            run(dir,args.toArray(String[]::new));
        }
        return output;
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
                "-filter_complex","[0:v]fps=30,tpad=stop_mode=clone:stop_duration=1,trim=duration="+LENGTH+",setpts=PTS-STARTPTS[scene];[1:v]scale=140:-1[brand];[scene][brand]overlay=W-w-30:H-h-30:format=auto,fps=30,tpad=stop_mode=clone:stop_duration=1,trim=duration="+LENGTH+"[v]",
                "-map","[v]","-map","0:a:0","-af","aresample=48000,apad,atrim=duration="+LENGTH+",asetpts=PTS-STARTPTS","-t",String.valueOf(LENGTH)));
        args.addAll(videoOptions("22","5000k","10000k"));
        args.addAll(List.of("-c:a","aac","-b:a","128k","-movflags","+faststart",output.toString()));
        run(dir,args.toArray(String[]::new));
        return output;
    }
    static Path vertical(Path dir,Path source)throws Exception {return vertical(dir,source,"");}
    static Path vertical(Path dir,Path source,String focusTrack)throws Exception {
        return vertical(dir,source,focusTrack,false);
    }
    static Path vertical(Path dir,Path source,String focusTrack,boolean finale)throws Exception {
        return vertical(dir,source,focusTrack,finale,LENGTH);
    }
    static Path vertical(Path dir,Path source,String focusTrack,boolean finale,int seconds)throws Exception {
        String photoAt=HighlightEdit.seconds(seconds*1000-HighlightFinale.MS);
        Path out=dir.resolve("portrait.mp4");
        boolean tracked=!HighlightEdit.points(focusTrack,HighlightEdit.TOTAL,180).isEmpty();
        String crop=tracked?"crop=480:360:x='"+HighlightEdit.cropExpression(focusTrack,true)+"':y='"+HighlightEdit.cropExpression(focusTrack,false)+"'":
                "crop=960:720:(iw-ow)/2:(ih-oh)/2";
        // Editorial two-plan portrait: the complete original live game remains
        // visible below the reaction, including the word, timer, camp and
        // diversions. The top image follows the recorded safe camera geometry.
        // Allow room at the edges and bottom for a social app's own controls.
        // At the awards replace the moving close-up and game inset with one
        // complete stage, so the last camera position cannot crop a winner.
        String until=finale?":enable='lt(t,"+photoAt+")'":"";
        String graph="[0:v:0]scale=1920:1080:force_original_aspect_ratio=decrease,pad=1920:1080:(ow-iw)/2:(oh-ih)/2,setsar=1,"
                +(finale?"split=4[bg][wide][detail][photo];[photo]scale=1080:608:flags=fast_bilinear,setsar=1[stage];":"split=3[bg][wide][detail];")
                +"[bg]scale=270:480:force_original_aspect_ratio=increase,crop=270:480,boxblur=18:3,scale=1080:1920,eq=brightness=-0.30:saturation=0.68[b];"
                +"[wide]scale=1024:576:flags=lanczos[w];[detail]"+crop+",scale=1024:768:flags=lanczos[d];"
                +"[b]drawbox=x=24:y=134:w=1032:h=776:color=0xefd39c:t=4"+until+",drawbox=x=24:y=958:w=1032:h=584:color=0xefd39c:t=4"+until+"[frame];"
                +"[frame][d]overlay=28:138"+until+"[front];[front][w]overlay=28:962"+until
                +(finale?"[game];[game][stage]overlay=0:656:enable='gte(t,"+photoAt+")'":"")
                +"[scene];[1:v]scale=96:-1[brand];[scene][brand]overlay=(W-w)/2:18,setsar=1,fps=30[v]";
        List<String> args=new ArrayList<>(List.of("-threads","1","-i",source.toString(),"-i",logo(dir).toString(),"-filter_complex",graph,
                "-map","[v]","-map","0:a:0","-t",String.valueOf(seconds)));
        args.addAll(videoOptions("22","5500k","11000k"));
        args.addAll(List.of("-c:a","aac","-b:a","128k","-movflags","+faststart",out.toString()));
        run(dir,args.toArray(String[]::new));return out;
    }
}
