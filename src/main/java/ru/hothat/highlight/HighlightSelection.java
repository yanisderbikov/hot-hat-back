package ru.hothat.highlight;

import java.util.*;

/** Select complete voted episodes before isolated high-energy chunks. */
final class HighlightSelection {
    static final long BEFORE=8000, AFTER=5000;
    private static long n(Map<String,Object> row,String field){return ((Number)row.get(field)).longValue();}
    private static long start(Map<String,Object> row){return n(row,"start_ms");}
    private static long end(Map<String,Object> row){return start(row)+n(row,"duration_ms");}
    private static boolean intersects(Map<String,Object> row,long from,long to){return start(row)<=to&&end(row)>=from;}
    private static boolean distinct(List<Map<String,Object>> chosen,Map<String,Object> row){
        return chosen.stream().noneMatch(p->Math.abs(start(p)-start(row))<4000);
    }
    private static double importance(Map<String,Object> row){
        Object rank=row.get("rank"),score=row.get("score");
        return rank instanceof Number n?n.doubleValue():score instanceof Number n?n.doubleValue():0;
    }
    private record Episode(long first,long last,Set<String> voters) {}
    static List<Map<String,Object>> choose(List<Map<String,Object>> ranked,List<Map<String,Object>> marks,int limit){
        List<Episode> episodes=new ArrayList<>();
        for(Map<String,Object> m:marks.stream().sorted(Comparator.comparingLong(p->n(p,"at_ms"))).toList()){
            long t=n(m,"at_ms"); String uid=String.valueOf(m.get("uid"));
            Episode previous=episodes.isEmpty()?null:episodes.get(episodes.size()-1);
            if(previous!=null&&t-previous.last<=4000&&t-previous.first<=8000){
                previous.voters.add(uid);
                episodes.set(episodes.size()-1,new Episode(previous.first,t,previous.voters));
            }else episodes.add(new Episode(t,t,new HashSet<>(Set.of(uid))));
        }
        episodes.sort(Comparator.comparingInt((Episode e)->e.voters.size()).reversed().thenComparingLong(e->e.first));
        List<Map<String,Object>> chosen=new ArrayList<>();
        for(Episode e:episodes){
            // Start before the first reaction, keep the punchline and aftermath.
            List<Map<String,Object>> window=ranked.stream().filter(p->intersects(p,e.first-BEFORE,e.last+AFTER))
                    .sorted(Comparator.comparingLong(HighlightSelection::start)).toList();
            for(Map<String,Object> p:window){
                if(chosen.size()==limit)break;
                if(distinct(chosen,p))chosen.add(p);
            }
            if(chosen.size()==limit)break;
        }
        // No votes? Prefer actual action, then a neighbouring chunk for context.
        for(Map<String,Object> p:ranked){
            if(chosen.size()==limit)break;
            if(distinct(chosen,p)){
                chosen.add(p);
                if(chosen.size()<limit){
                    ranked.stream().filter(q->distinct(chosen,q)&&Math.abs(start(q)-end(p))<=1250)
                        .min(Comparator.comparingLong(HighlightSelection::start)).ifPresent(chosen::add);
                }
            }
        }
        chosen.sort(Comparator.comparingLong(HighlightSelection::start));
        // Chronology belongs inside each episode, not between episodes.
        // Start with the group containing the strongest vote/action, retain
        // pre-roll and aftermath in their original order.
        List<List<Map<String,Object>>> groups=new ArrayList<>();
        for(Map<String,Object> piece:chosen){
            List<Map<String,Object>> current=groups.isEmpty()?null:groups.get(groups.size()-1);
            if(current==null||start(piece)-end(current.get(current.size()-1))>1500){current=new ArrayList<>();groups.add(current);}
            current.add(piece);
        }
        groups.sort(Comparator.comparingDouble((List<Map<String,Object>> group)->group.stream().mapToDouble(HighlightSelection::importance).max().orElse(0)).reversed());
        return groups.stream().flatMap(List::stream).toList();
    }
}
