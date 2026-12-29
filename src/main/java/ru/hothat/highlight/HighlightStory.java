package ru.hothat.highlight;

import java.util.*;
import static ru.hothat.highlight.HighlightSelection.n;

/** Small bounded edit decision list. No raw IDs, speech or client filter expressions. */
final class HighlightStory {
    record Info(int kind,int team,int subject,boolean continuation,String voice) {
        boolean speakingAtEnd(){return voice.lastIndexOf('1')>=Math.max(0,voice.length()-4);}
        int tail(){
            int last=voice.lastIndexOf('1');
            return last<0?0:Math.max(0,Math.min(400,(voice.length()-last-1)*50-170));
        }
        int activity(){return kind>3?Integer.highestOneBit(kind):kind&2;}
    }
    static String clean(String raw,int duration,String encoded){
        if(raw!=null&&raw.length()<=156&&raw.matches("[0-9]{1,3}:[0-9]{1,2}:[0-9]{1,2}:[01]:[01]{1,140}")){
            String[] values=raw.split(":");
            if(Integer.parseInt(values[0])<=255&&Math.abs(values[4].length()*50-duration)<=400)return raw;
        }
        // Older recorders have no separate mic bus. Treat any audible sound
        // as protected there, even if it might be music.
        return encoded.isEmpty()?"":"0:0:0:0:"+encoded;
    }
    static Info info(Map<String,Object> row){
        String raw=clean(Objects.toString(row.get("story"),""),(int)n(row,"duration_ms"),"");
        if(raw.isEmpty())return new Info(0,0,0,false,"");
        String[] a=raw.split(":");
        return new Info(Integer.parseInt(a[0]),Integer.parseInt(a[1]),Integer.parseInt(a[2]),a[3].equals("1"),a[4]);
    }
    static long start(Map<String,Object> r){return (long)n(r,"start_ms");}
    static int length(Map<String,Object> r){return (int)n(r,"duration_ms");}
    static boolean near(Map<String,Object> a,Map<String,Object> b){
        return Math.abs(start(a)+length(a)-start(b))<300;
    }

    static Map<String,Object> bestScene(List<Map<String,Object>> candidates,
            List<Map<String,Object>> rows,List<Map<String,Object>> marks){
        Map<String,Object> best=null;
        double high=-1;
        for(var scene:candidates){
            long end=((Number)scene.get("end_ms")).longValue();
            long votes=marks.stream().filter(m->n(m,"at_ms")>=end-10000 && n(m,"at_ms")<=end+4500)
                .map(m->m.get("uid")).distinct().count();
            double reaction=rows.stream().filter(r->start(r)+length(r)>end-10000 && start(r)<end+3500)
                .mapToDouble(r->n(r,"score")+.25*n(r,"audio_score")+.12*n(r,"hook_score")).max().orElse(0);
            double score=reaction+Math.min(votes,4)*12;
            if(score>high){best=scene;high=score;}
        }
        return best;
    }

    // Reserve coverage for the best example of each activity, team and
    // time window. A room full of loud voices must not evict every prank.
    static List<Map<String,Object>> retain(List<Map<String,Object>> rows){
        if(rows.size()<=16)return rows;
        var kept=new ArrayList<Map<String,Object>>();
        var pool=new ArrayList<>(rows);
        var seen=new HashSet<Integer>();var teams=new HashSet<Integer>();var times=new HashSet<Long>();
        var tags=new IdentityHashMap<Map<String,Object>,Info>();
        for(var row:pool)tags.put(row,info(row));
        while(kept.size()<16){
            var best=pool.stream().max(Comparator.comparingDouble(row->{
                Info tag=tags.get(row);
                if(Objects.toString(row.get("story"),"").startsWith("scene:") && kept.stream().filter(r->Objects.toString(r.get("story"),"").startsWith("scene:")).count()<4)return 500+n(row,"rank");
                double value=n(row,"rank")+.19*n(row,"hook_score");
                if ((tag.kind&124)!=0 && (tag.kind&3)!=0) value+=8;
                if(!seen.contains(tag.activity())&&tag.kind>0)value+=45;
                // Keep room for complete, concise exchanges. Long linked
                // chains otherwise occupy all 16 slots before we can edit.
                if(!tag.continuation&&!tag.speakingAtEnd()&&length(row)<5300)value+=8;
                if(tag.continuation||tag.speakingAtEnd())value-=4;
                if(tag.kind==0&&n(row,"score")<12)value-=16;
                if(!teams.contains(tag.team))value+=15;
                if(!times.contains(start(row)/25000))value+=11;
                for(var old:kept){
                    if(near(row,old)&&tags.get(old).continuation||near(old,row)&&tag.continuation)value+=24;
                }
                return value;
            })).orElseThrow();
            kept.add(best);pool.remove(best);seen.add(tags.get(best).activity());
            teams.add(tags.get(best).team);times.add(start(best)/25000);
        }
        return kept;
    }

    record Cut(Map<String,Object> row,int from,int until,boolean opening) {}
    private static final class Scene {
        List<Cut> cuts=new ArrayList<>();
        int ms,kind,team,subject;
        double quality,hook,firstBeat,audible;
        boolean broken;
        long time;
        void append(Map<String,Object> row,Info tag,double votes){
            if(cuts.isEmpty()){
                time=start(row);
                firstBeat=n(row,"hook_score");
            }
            audible=Math.max(audible,n(row,"audio_score"));
            cuts.add(new Cut(row,0,length(row),false));ms+=length(row);
            kind|=tag.kind;
            double value=n(row,"score")+.12*n(row,"hook_score")+votes*.42;
            if(value>=quality){team=tag.team;subject=tag.subject;quality=value;}
            hook=Math.max(hook,n(row,"hook_score"));
        }
        double opening(){
            // A great payoff cannot fully rescue a static opening. Reward
            // an immediate beat, a distinct reaction and corroborating sound.
            int actions=Integer.bitCount(kind&124);
            double mix=Math.min(2,actions)*6+(actions>0&&(kind&3)!=0?9:0);
            return quality*.52+hook*.18+firstBeat*.37+Math.min(7,audible*.095)+mix
                    +((kind&2)!=0?9:0)-Math.max(0,ms-5450)*.005
                    -Math.max(0,ms-10300)*.014-(broken?110:0)-(ms<1300?38:0);
        }
        // An isolated continuation can be salvaged only at a measured
        // internal pause. Never split joined pieces to hit a target length.
        void repair(boolean head,boolean tail){
            if(!head&&!tail)return;
            int i=head?0:cuts.size()-1;
            Cut c=cuts.get(i);String voice=info(c.row).voice;
            // Drop an orphaned word at a breath, preserving the onset of the next phrase.
            int pos=head?voice.indexOf("0000000"):voice.lastIndexOf("0000000");
            int point=(pos+(head?3:4))*50;
            if(pos<0||point-c.from<100||point>c.until-100||
                    (head?c.until-point:point-c.from)<1050){broken=true;return;}
            ms-=head?point-c.from:c.until-point;
            cuts.set(i,new Cut(c.row,head?point:c.from,head?c.until:point,false));
        }
    }
    static List<Cut> edit(List<Map<String,Object>> rows,List<Map<String,Object>> marks){
        return edit(rows,marks,HighlightEdit.TOTAL);
    }
    static List<Cut> edit(List<Map<String,Object>> rows,List<Map<String,Object>> marks,int target){
        var ordered=retain(rows).stream().sorted(Comparator.comparingLong(HighlightStory::start)).toList();
        if(ordered.isEmpty())return List.of();
        var boost=HighlightSelection.boosts(ordered,marks);
        List<Scene> scenes=new ArrayList<>();
        for(int i=0;i<ordered.size();){
            Scene scene=new Scene();
            boolean head=info(ordered.get(i)).continuation;
            boolean tail;
            do{
                var row=ordered.get(i++);Info tag=info(row);
                scene.append(row,tag,boost.getOrDefault(row,0.0));
                tail=tag.speakingAtEnd();
                if(i==ordered.size()||!near(row,ordered.get(i))||!(tail||info(ordered.get(i)).continuation))break;
            }while(scene.ms+length(ordered.get(i))<=Math.min(31300,target+1300));
            scene.repair(head,false);scene.repair(false,tail);
            scenes.add(scene);
        }
        // At most 16 candidates. Evaluate complete sequences, including
        // the actual opener-to-next cut, instead of sorting by loudness.
        int count=scenes.size(),chosen=0,first=0;
        // Choose the best complete scene across the pool once, before
        // optimising the remaining duration. A convenient exact sum must
        // never evict the strongest opening.
        int lead=0;
        for(int i=1;i<count;i++){
            var s=scenes.get(i);var top=scenes.get(lead);
            if(top.broken!=s.broken ? top.broken : s.opening()>top.opening()) lead=i;
        }
        double best=-Double.MAX_VALUE;
        for(int set=1;set<(1<<count);set++){
            if((set&(1<<lead))==0)continue;
            int total=0,opener=lead;
            for(int b=set;b!=0;b&=b-1){
                int i=Integer.numberOfTrailingZeros(b);Scene s=scenes.get(i);
                total+=s.ms;

            }
            if(total>target+2600)continue;
            int delta=Math.abs(total-target);
            double value=-delta*.007-Math.max(0,delta-1000)*.095+scenes.get(opener).opening()*.38;
            // Reserve one sustained exchange in the second act. A pair
            // counts only if the end of the first actually touches the next
            // source on the same game clock. Never lengthen a silent shot.
            int cursor=0,holds=0;
            Scene previous=null;int kinds=0;long teams=0,subjects=0;
            int rest=set^(1<<opener);
            for(int i=opener;i>=0;){
                Scene s=scenes.get(i);
                long team=1L<<s.team,who=1L<<s.subject;
                value+=(s.quality-40)*s.ms/4300.0+Integer.bitCount(s.kind&~kinds)*20;
                if(s.broken)value-=850;
                if(previous!=null && previous.subject==s.subject && previous.kind==s.kind &&
                        !near(previous.cuts.get(previous.cuts.size()-1).row,s.cuts.get(0).row))value-=21;
                value-=Math.max(0,s.ms-6300)*.011+Math.max(0,s.ms-9150)*.015;
                if(s.ms>=1900&&s.ms<=5450)value+=9;
                if(s.kind==0&&s.quality<16)value-=26;
                if(s.team>0&&(team&teams)==0)value+=14;
                if(s.subject>0&&(who&subjects)==0)value+=7;
                if(previous!=null){
                    if((previous.ms>=5500 && s.ms<=3700)||(s.ms>=5500 && previous.ms<=3700))value+=14;
                    if(s.kind==previous.kind)value-=10;
                    if((s.kind&previous.kind&124)!=0)value-=9;
                    if((s.kind&124)!=0&&(previous.kind&124)==0 || (s.kind&124)==0&&(previous.kind&124)!=0)value+=6;
                    if(s.team>0&&s.team==previous.team)value-=6;
                    if(s.subject>0&&s.subject==previous.subject)value-=6;
                    if(Math.abs(s.time-previous.time)<8500)value-=6;
                    if(((s.kind^previous.kind)&2)!=0)value+=5;
                }
                boolean linked=previous!=null && previous!=scenes.get(opener) && !previous.broken &&
                    previous.ms<5500 && s.ms<5500 && previous.ms+s.ms<=8900 &&
                    previous.ms+s.ms>=5700 && near(previous.cuts.get(previous.cuts.size()-1).row,s.cuts.get(0).row)
                    && previous.quality>=24 && previous.cuts.get(previous.cuts.size()-1).until==length(previous.cuts.get(previous.cuts.size()-1).row)
                    && s.cuts.get(0).from==0;
                if(cursor>=9000 && !s.broken && s.quality>=28 && (s.kind!=0||s.audible>=15)
                        && (linked || s.ms>=5500 && s.ms<=8900)){
                    if(++holds==1)value+=linked?72:54;
                    else value-=17;
                }
                cursor+=s.ms;
                previous=s;kinds|=s.kind;teams|=team;subjects|=who;
                i=rest==0?-1:Integer.numberOfTrailingZeros(rest);rest&=rest-1;
            }
            int episodes=Integer.bitCount(set);
            value+=Math.min(target/4100,episodes)*9-Math.max(0,episodes-target/3500)*9;
            if(value>best){best=value;chosen=set;first=opener;}
        }
        List<Cut> result=new ArrayList<>();
        for(var c:scenes.get(first).cuts)result.add(new Cut(c.row,c.from,c.until,true));
        for(int i=0;i<count;i++)if(i!=first&&(chosen&(1<<i))!=0)result.addAll(scenes.get(i).cuts);
        // For the lossless MP4 path only spend verified trailing silence.
        int excess=result.stream().mapToInt(c->c.until-c.from).sum()-target;
        for(int i=result.size()-1;i>=0&&excess>0;i--){
            Cut c=result.get(i);
            if(c.until!=length(c.row))continue;
            int take=Math.min(excess,info(c.row).tail());
            if(take>0){result.set(i,new Cut(c.row,c.from,c.until-take,c.opening));excess-=take;}
        }
        return result;
    }
}
