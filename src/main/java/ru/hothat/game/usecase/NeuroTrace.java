package ru.hothat.game.usecase;

import lombok.extern.slf4j.Slf4j;
import ru.hothat.config.ApiException;
import java.util.*;
import java.util.function.Supplier;

/** Evidence only. Never used as an order, an ACK or authority to play a clip. */
@Slf4j
public final class NeuroTrace {
    private NeuroTrace(){}
    public record Point(String type,String id,String eventId,String code,Integer status,
                        Integer elapsedMs,Integer mediaMs,Integer gameNumber,Long at){}
    public record Batch(List<Point> points){}
    private static final Set<String> EVENTS=Set.of(
        "reference_phase","reference_deferred","reference_ready","reference_capture_failed",
        "generation_click","generation_accepted","generation_request_failed","generation_state",
        "status_lost","status_restored","shot_available","shot_blocked","shot_click","shot_accepted",
        "shot_rejected","scene_skipped","scene_received","scene_downloaded","scene_started",
        "scene_finished","scene_error","ack_sent","ack_failed","page_hidden");
    // No account names or raw UIDs. Pseudonyms are local to this room and process.
    private static final Map<String,Actor> actors=new LinkedHashMap<>(64,.75f,true);
    private static final class Actor {
        final String ref=UUID.randomUUID().toString().substring(0,12);
        long minute;
        int count;
    }
    private static synchronized Actor actor(String room,String uid){
        var a=actors.computeIfAbsent(room+"\0"+uid,k->new Actor());
        if(actors.size()>4096)actors.remove(actors.keySet().iterator().next());
        return a;
    }
    static String ref(String room,String uid){return actor(room,uid).ref;}
    private static synchronized boolean allow(Actor a){
        long minute=System.currentTimeMillis()/60000;
        if(a.minute!=minute){a.minute=minute;a.count=0;}
        return ++a.count<=160;
    }
    private static String roomTag(String s){return s!=null&&s.matches("[A-Za-z0-9_-]{1,80}")?s:"-";}
    static String order(String s){return s!=null&&s.matches("[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}")?s:"-";}
    static String event(String s){return s!=null&&s.matches("sab_[A-Za-z0-9_-]{1,64}")?s:"-";}
    static String code(String s){return s!=null&&s.matches("[A-Z][A-Z0-9_]{0,79}")?s:"-";}
    private static int value(Integer n,int max){return n!=null&&n>=0&&n<=max?n:-1;}
    public static void record(String room,String uid,Batch batch){
        if(batch==null||batch.points()==null||batch.points().size()>20)throw ApiException.of("NEURO_GAME_TIMING_INVALID",400);
        Actor a=actor(room,uid);
        for(Point p:batch.points()){
            if(p==null||p.type()==null||!EVENTS.contains(p.type())||!allow(a))continue;
            log.info("NEURO_CLIENT room={} game={} actor={} order={} event={} step={} code={} http={} elapsedMs={} mediaMs={} clientAt={}",
                roomTag(room),value(p.gameNumber(),1000000),a.ref,order(p.id()),event(p.eventId()),p.type(),
                code(p.code()),value(p.status(),599),value(p.elapsedMs(),86400000),value(p.mediaMs(),60000),p.at());
        }
    }
    public static <T> T action(String step,String room,String uid,String id,Supplier<T> operation){
        try{return operation.get();}
        catch(RuntimeException ex){
            log.warn("NEURO_REJECT room={} actor={} order={} step={} code={} http={}",
                roomTag(room),ref(room,uid),order(id),step,ex instanceof ApiException a?code(a.getCode()):ex.getClass().getSimpleName(),
                ex instanceof ApiException a?a.getStatus():500);
            throw ex;
        }
    }
}
