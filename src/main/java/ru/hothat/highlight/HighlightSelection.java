package ru.hothat.highlight;

import java.util.*;

/** Automatic interest drives the edit. Votes are bounded hints about where to look. */
final class HighlightSelection {
    static final long BEFORE=12000, AFTER=3500;
    static double n(Map<String,Object> row,String field){return row.get(field) instanceof Number x?x.doubleValue():0;}
    private static long start(Map<String,Object> row){return (long)n(row,"start_ms");}
    private static long end(Map<String,Object> row){return start(row)+(long)n(row,"duration_ms");}
    private static long peak(Map<String,Object> row){return start(row)+(long)n(row,"peak_ms");}
    private static double automatic(Map<String,Object> row){return n(row,"score") + n(row,"hook_score")*.12;}
    private static boolean distinct(List<Map<String,Object>> chosen,Map<String,Object> row){
        return chosen.stream().noneMatch(p->Math.abs(start(p)-start(row))<Math.min(3500,Math.max(500,(end(p)-start(p))*.7)));
    }
    // One person gets no more than a small hint even if pressing all game.
    // Distinct participants reporting within 3s strengthen the same reaction.
    static double voteBoost(int distinct){return distinct<=0?0:distinct==1?4:Math.min(25,7+distinct*4);}
    private record Cluster(long first,long last,Set<String> voters) {}
    static List<Map<String,Object>> choose(List<Map<String,Object>> ranked,List<Map<String,Object>> marks,int limit){
        List<Cluster> votes=new ArrayList<>();
        for(Map<String,Object> m:marks.stream().sorted(Comparator.comparingDouble(p->n(p,"at_ms"))).toList()){
            long t=(long)n(m,"at_ms");String uid=String.valueOf(m.get("uid"));
            Cluster prior=votes.isEmpty()?null:votes.get(votes.size()-1);
            if(prior!=null&&t-prior.first<=3000){
                prior.voters.add(uid);votes.set(votes.size()-1,new Cluster(prior.first,t,prior.voters));
            }else votes.add(new Cluster(t,t,new HashSet<>(Set.of(uid))));
        }
        Map<Map<String,Object>,Double> boosts=new HashMap<>();
        for(Cluster v:votes){
            // Find the actual reaction peak before (or just after) the presses.
            // Time proximity matters, but a loud/visual payoff beats idle footage.
            var best=ranked.stream().filter(p->peak(p)>=v.first-BEFORE&&peak(p)<=v.last+AFTER)
                .max(Comparator.comparingDouble(p->automatic(p)-Math.abs(peak(p)-v.first)/850.0));
            best.ifPresent(p->boosts.merge(p,voteBoost(v.voters.size()),Math::max));
        }
        Comparator<Map<String,Object>> byRank=Comparator.comparingDouble((Map<String,Object> p)->
            automatic(p)+boosts.getOrDefault(p,0.0)).reversed().thenComparingLong(HighlightSelection::start);
        var ordered=ranked.stream().sorted(byRank).toList();
        List<Map<String,Object>> chosen=new ArrayList<>();
        for(var p:ordered){
            if(chosen.size()>=limit)break;
            if(!distinct(chosen,p))continue;
            chosen.add(p);
            // Retain context only when it contributes action. Never consume
            // 8 seconds merely because a player pressed the bookmark button.
            if(chosen.size()<limit&&automatic(p)>=16){
                var adjacent=ranked.stream().filter(q->distinct(chosen,q)&&
                    (Math.abs(start(q)-end(p))<=1400||Math.abs(start(p)-end(q))<=1400)&&
                    automatic(q)>=Math.max(12,automatic(p)*.42))
                    .max(Comparator.comparingDouble(HighlightSelection::automatic));
                adjacent.ifPresent(chosen::add);
            }
        }
        // Actual sequence within a genuinely contiguous episode, strongest
        // automatic reaction first among episodes; votes break close ties.
        chosen.sort(Comparator.comparingLong(HighlightSelection::start));
        List<List<Map<String,Object>>> groups=new ArrayList<>();
        for(var p:chosen){
            var group=groups.isEmpty()?null:groups.get(groups.size()-1);
            if(group==null||start(p)-end(group.get(group.size()-1))>1400){group=new ArrayList<>();groups.add(group);}
            group.add(p);
        }
        groups.sort(Comparator.comparingDouble((List<Map<String,Object>> group)->
            group.stream().mapToDouble(p->automatic(p)+Math.min(12,boosts.getOrDefault(p,0.0))).max().orElse(0)).reversed());
        return groups.stream().flatMap(List::stream).toList();
    }
}
