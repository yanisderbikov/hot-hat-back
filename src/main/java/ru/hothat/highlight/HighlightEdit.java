package ru.hothat.highlight;

import java.nio.file.Path;
import java.util.*;

/** Small, validated metadata for the actual capture. No participant IDs or media here. */
final class HighlightEdit {
    record Point(int ms,int x,int y){}
    record Source(Path path,String track,double hook,double score,int peakMs,int fromMs,int takeMs,boolean fullScene){
        Source(Path path,String track,double hook,double score,int peakMs,int fromMs,int takeMs){
            this(path,track,hook,score,peakMs,fromMs,takeMs,false);
        }
        Source(Path path,String track,double hook,double score,int peakMs){this(path,track,hook,score,peakMs,0,0);}
        Source(Path path,String track,double hook,double score){this(path,track,hook,score,0);}
    }
    record Shot(Source source,int ms,boolean replay){}
    record Result(Path video,String focusTrack){}
    static final int TOTAL=45000,SEGMENT=5000,TEASER=1500;
    private static final Point CENTER=new Point(0,960,540);
    static List<Point> points(String raw,int maxTime,int maxSamples){
        if(raw==null||raw.length()>12000)return List.of();
        List<Point> result=new ArrayList<>();
        int last=-1;
        for(String row:raw.split(";")){
            if(result.size()>=maxSamples)break;
            if(!row.matches("\\d{1,5}:\\d{1,4}:\\d{1,4}"))continue;
            String[] p=row.split(":");int t=Integer.parseInt(p[0]),x=Integer.parseInt(p[1]),y=Integer.parseInt(p[2]);
            if(t<0||t>maxTime||t<=last||x<0||x>1920||y<0||y>1080)continue;
            result.add(new Point(t,x,y));last=t;
        }
        return result;
    }
    static String sanitize(String raw,int duration){
        return serialize(points(raw,Math.min(7000,duration),22));
    }
    private static String serialize(List<Point> p){
        return String.join(";",p.stream().map(a->a.ms+":"+a.x+":"+a.y).toList());
    }
    private static List<Shot> conform(List<Source> sources){
        return conform(sources,TOTAL);
    }
    static List<Shot> conform(List<Source> sources,int target){
        var flexible=sources.stream().filter(s->!s.fullScene).toList();
        int budget=target-sources.stream().filter(Source::fullScene).mapToInt(Source::takeMs).sum();
        List<Source> order=new ArrayList<>(sources);
        int raw=flexible.stream().mapToInt(Source::takeMs).sum();
        int next=0;
        // Only repeat gameplay in a short match, never the featured scene.
        while(raw>0 && raw<budget-2400 && order.size()<32){
            Source s=flexible.get(next++%flexible.size());
            if(raw>=budget-5500 && Math.abs(raw+s.takeMs-budget)>budget-raw)break;
            order.add(s);raw+=s.takeMs;
        }
        int elapsed=0,offset=0;
        List<Shot> result=new ArrayList<>();
        for(int i=0;i<order.size();i++){
            Source s=order.get(i);
            if(s.fullScene){
                result.add(new Shot(s,s.takeMs,false));
                continue;
            }
            elapsed+=s.takeMs;
            int until=(int)Math.round(Math.round(budget*.03*elapsed/raw)*1000.0/30);
            result.add(new Shot(s,until-offset,i>=sources.size()));offset=until;
        }
        return result;
    }
    static List<Shot> plan(List<Source> sources){
        if(sources.isEmpty())return List.of();
        if(sources.stream().allMatch(s->s.takeMs>0))return conform(sources);
        List<Source> originals=new ArrayList<>(sources.stream().limit(12).toList());
        // Sources are chronological. Only the strongest complete shot is
        // moved to the opening; the other shots keep the match's timeline.
        Source hook=originals.stream().max(Comparator.comparingDouble(s->s.score+s.hook*.22)).orElseThrow();
        List<Source> story=new ArrayList<>(originals);story.remove(hook);
        List<Shot> result=new ArrayList<>();
        // More short reactions when there is enough good footage, instead of
        // always spending five seconds on every event. Keep late peaks intact.
        List<Source> sequence=new ArrayList<>();sequence.add(hook);sequence.addAll(story);
        Map<Source,Integer> durations=new IdentityHashMap<>();
        if(sequence.size()>9){
            int base=TOTAL/sequence.size();int extra=TOTAL-base*sequence.size();
            for(Source source:sequence)durations.put(source,base+(extra-->0?1:0));
            for(Source source:sequence){
                int need=Math.min(SEGMENT,Math.max(3000,source.peakMs+650));
                int current=durations.get(source);
                if(need<=current)continue;
                for(Source donor:sequence.stream().sorted(Comparator.comparingDouble(Source::score)).toList()){
                    if(donor==source)continue;
                    int floor=Math.min(SEGMENT,Math.max(2850,donor.peakMs+450));
                    int give=Math.min(need-current,Math.max(0,durations.get(donor)-floor));
                    durations.put(donor,durations.get(donor)-give);current+=give;
                    if(current>=need)break;
                }
                durations.put(source,current);
            }
        }
        int remaining=TOTAL;
        for(Source source:sequence){
            if(remaining<=0)break;
            int amount=Math.min(remaining,durations.getOrDefault(source,SEGMENT));
            result.add(new Shot(source,amount,false));remaining-=amount;
        }
        // Very short test games have fewer than nine pieces. Any necessary
        // replay cycles follow chronology, and are explicitly marked.
        int index=0;
        while(remaining>0){
            int amount=Math.min(remaining,SEGMENT);
            result.add(new Shot(originals.get(index++%originals.size()),amount,true));
            remaining-=amount;
        }
        return result;
    }
    static String timeline(List<Shot> shots){
        List<Point> output=new ArrayList<>();int offset=0;
        boolean any=shots.stream().anyMatch(s->!points(s.source.track,7000,22).isEmpty());
        if(!any)return "";
        for(Shot shot:shots){
            List<Point> p=points(shot.source.track,7000,22);
            Point initial=p.isEmpty()?CENTER:p.get(0);
            int from=shot.source.fromMs,span=shot.source.takeMs>0?shot.source.takeMs:shot.ms;
            for(Point point:p)if(point.ms<=from)initial=point;
            output.add(new Point(offset,initial.x,initial.y));
            Point last=initial;
            for(Point point:p){
                if(point.ms<=from||point.ms>=from+span)continue;
                output.add(new Point(offset+(int)Math.round((point.ms-from)*shot.ms/(double)span),point.x,point.y));last=point;
            }
            // Hold focus through the end of each shot. In particular, do not
            // interpolate across a hard editorial cut into another team.
            if(shot.ms>1)output.add(new Point(offset+shot.ms-1,last.x,last.y));
            offset+=shot.ms;
        }
        return serialize(output);
    }
    static String cropExpression(String track,boolean x){
        List<Point> p=points(track,TOTAL,500);
        if(p.isEmpty())return x?"(iw-ow)/2":"(ih-oh)/2";
        int crop=x?480:360,max=x?1920-crop:1080-crop;
        // Fixed 4:3 crop follows the actual recorded inset/seat. Build a
        // balanced expression tree so a busy 45s clip cannot exceed FFmpeg's
        // expression parser recursion limit. A large move is a camera cut;
        // a small move eases over at most 230ms.
        String initial=Integer.toString(value(p.get(0),x,crop,max)),last=Integer.toString(value(p.get(p.size()-1),x,crop,max));
        if(p.size()==1)return initial;
        return "if(lt(t,"+seconds(p.get(0).ms)+"),"+initial+",if(lt(t,"+seconds(p.get(p.size()-1).ms)+"),"+range(p,0,p.size()-1,x,crop,max)+","+last+"))";
    }
    private static String range(List<Point> p,int lo,int hi,boolean x,int crop,int max){
        if(hi-lo>1){int mid=(lo+hi)/2;return "if(lt(t,"+seconds(p.get(mid).ms)+"),"+range(p,lo,mid,x,crop,max)+","+range(p,mid,hi,x,crop,max)+")";}
        Point a=p.get(lo),b=p.get(hi);int start=value(a,x,crop,max),end=value(b,x,crop,max);
        double dist=Math.hypot(a.x-b.x,a.y-b.y);int span=Math.min(230,b.ms-a.ms),onset=b.ms-span;
        if(start==end||dist>180||span<30)return Integer.toString(start);
        String progress="(t-"+seconds(onset)+")/"+seconds(span);
        return "if(lt(t,"+seconds(onset)+"),"+start+","+start+"+("+ (end-start)+")*("+progress+")*("+progress+")*(3-2*("+progress+")))";
    }
    private static int value(Point p,boolean x,int crop,int max){return Math.max(0,Math.min(max,(x?p.x:p.y)-crop/2));}
    static String seconds(int ms){return String.format(Locale.ROOT,"%.3f",ms/1000.0);}
}
