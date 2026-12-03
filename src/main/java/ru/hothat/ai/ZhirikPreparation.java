package ru.hothat.ai;

import java.util.Map;
import java.util.LinkedHashMap;

/** Bounded, room/seat-specific preparation state. No raw audio or conversation
 * transcript; only short acting observations. Reprepare after process restart. */
public final class ZhirikPreparation {
    private ZhirikPreparation() {}
    private static final long TTL=30*60_000L;
    private static final int LIMIT=256;
    private static final Map<String, State> states=new LinkedHashMap<>();
    public record State(String session,int percent,String stage,String notes,long updated) {
        public boolean ready(){return percent==100 && "ready".equals(stage) && !notes.isBlank();}
    }
    private static String key(String room,String bot){return room+":"+bot;}
    public static synchronized State get(String room,String bot){
        states.entrySet().removeIf(e->System.currentTimeMillis()-e.getValue().updated()>TTL);
        return states.getOrDefault(key(room,bot),new State("",0,"idle","",0));
    }
    public static synchronized void begin(String room,String bot,String session){
        get(room,bot);
        if(states.size()>=LIMIT)states.remove(states.keySet().iterator().next());
        states.put(key(room,bot),new State(session,5,"dispatch","",System.currentTimeMillis()));
    }
    public static synchronized boolean update(String room,String bot,String session,int percent,String stage,String notes){
        State prior=get(room,bot);
        if(!session.equals(prior.session())||prior.ready())return false;
        if(percent==100 && (notes==null||notes.isBlank()||!"ready".equals(stage)))return false;
        if(!"failed".equals(stage)&&percent<prior.percent())return false;
        states.put(key(room,bot),new State(session,percent,stage,notes==null?"":notes,System.currentTimeMillis()));
        return true;
    }
}
