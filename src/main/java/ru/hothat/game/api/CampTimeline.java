package ru.hothat.game.api;

import java.util.*;
import org.springframework.stereotype.Component;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;
import ru.hothat.game.domain.MatchState;
import ru.hothat.game.domain.MatchPhase;
import ru.hothat.game.domain.TurnRules;

/** One authoritative, idempotent schedule per match. Only normalized tile geometry travels. */
@Component
public final class CampTimeline {
    public record Rect(double left,double right,double top,double bottom) {
        boolean valid(){return left>=-.1&&right<=1.1&&top>=-.1&&bottom<=1.1&&right-left>.015&&bottom-top>.015;}
    }
    public record Request(int game,String turn,String id,String type,String targetUid,String text,int marker,Rect rect,List<Rect> webcams){}
    public record Cue(String roomId,int game,String turn,String id,String type,String targetUid,String attackerUid,
                      String text,int marker,int seed,long at,long expires,long tick,Rect rect,List<Rect> webcams){}
    private final Map<String,LinkedHashMap<String,Cue>> games=new LinkedHashMap<>(16,.75f,true);
    public synchronized Cue reserve(MatchState m,HotHatUser u,Request r,long now){
        return reserve(m,u,r,now,false);
    }

    private static final List<String> LINES=List.of("МЫСЛЬ В ПУТИ","ПИНГ У МУЗЫ","ГУГЛ МОЛЧИТ",
            "НЕСУ ЧУШЬ","УМ НА ПАУЗЕ","ГДЕ МОЙ ОСКАР","ЛОВЛЮ НАМЕК","ВИЖУ БУКВЫ","ТУТ БЫЛ УМ",
            "МУЗА НА ОБЕДЕ","СВЯЗЬ С КОСМОСОМ","ОТВЕТ В ОТПУСКЕ");
    public synchronized boolean botMove(MatchState m,String turn,String uid,int seed,long now){
        if(!ru.hothat.ai.AiVoiceSeatPolicy.isAi(uid)||!m.isPlayer(uid)||m.isRanked()
                ||!Objects.equals(turn,m.getTurnId())||m.getLocks().replacementRunning(now))return false;
        var left=new Rect(.29,.43,.58,.77);
        var right=new Rect(.57,.71,.58,.77);
        boolean explain=(seed&1)==0;
        String type=switch(seed/2%5){case 0->"dance";case 1->"wash";default->"write";};
        String target=explain?m.getExplainerUid():m.getGuesserUid();
        if(target==null)return false;
        var request=new Request(m.getGameNumber(),turn,UUID.nameUUIDFromBytes(("ai:"+m.getRoomId()+":"+turn)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString(),type,target,
                "write".equals(type)?LINES.get(seed/10%LINES.size()):null,seed%7,explain?left:right,List.of(left,right));
        reserve(m,new HotHatUser(uid,"","",false,false,false),request,now,true);
        return true;
    }

    private Cue reserve(MatchState m,HotHatUser u,Request r,long now,boolean bot){
        String uid=u.uid(),room=m.getRoomId();
        if(!m.isSabotageMode()||(!bot&&!m.isNeuroHuman(uid))||!m.getPhase().live()||m.isPaused()
                ||m.getGameNumber()!=r.game()||!Objects.equals(m.getTurnId(),r.turn())||m.getSceneEpochMs()<=0)
            throw ApiException.of("WEAPON_NOT_ELIGIBLE",409);
        if(r.id()==null||!r.id().matches("[a-f0-9-]{36}")||r.type()==null||!Set.of("dance","banner","wash","clean","write").contains(r.type())
            ||r.marker()<0||r.marker()>6||r.rect()==null||!r.rect().valid()||r.webcams()==null||r.webcams().size()>20
            ||r.webcams().stream().anyMatch(v->v==null||!v.valid()))throw ApiException.of("WEAPON_INVALID",400);
        boolean clean=r.type().equals("clean"),write=r.type().equals("write"),banner=r.type().equals("banner");
        if((banner&&(!u.owner()||u.guest()))||(clean?!uid.equals(r.targetUid()):
            m.getPhase()!=MatchPhase.ACTIVE||m.activeRoster().contains(uid)||!m.activeRoster().contains(r.targetUid())
            ||!(Objects.equals(m.getExplainerUid(),r.targetUid())||Objects.equals(m.getGuesserUid(),r.targetUid()))))
            throw ApiException.of("WEAPON_NOT_ELIGIBLE",403);
        if(write&&(r.text()==null||r.text().isBlank()||r.text().length()>24||r.text().chars().anyMatch(Character::isISOControl)))
            throw ApiException.of("WEAPON_INVALID",400);
        var ledger=games.computeIfAbsent(room+":"+r.game(),k->new LinkedHashMap<>());
        if(games.size()>256)games.remove(games.keySet().iterator().next());
        var prior=ledger.get(r.id());
        if(prior!=null){
            if(!uid.equals(prior.attackerUid())||!r.targetUid().equals(prior.targetUid())||!r.type().equals(prior.type()))
                throw ApiException.of("WEAPON_INVALID",409);
            return prior;
        }
        long remaining=TurnRules.remainingMs(m,now);
        if(!clean&&remaining<(banner?24000:write?13000+1200L*r.text().length():29000))
            throw ApiException.of("NOT_ENOUGH_TIME",409);
        ledger.values().removeIf(c->now>=c.expires()||(!Objects.equals(c.turn(),r.turn())&&!Set.of("clean","write").contains(c.type())));
        if(clean && ledger.values().stream().filter(c -> "clean".equals(c.type())).count() >= 2)
            throw ApiException.of("CAMP_CLEAN_BUSY",409);
        if(ledger.values().stream().anyMatch(c->r.targetUid().equals(c.targetUid())))
            throw ApiException.of("CAMP_TARGET_BUSY",409);
        long epoch=m.getSceneEpochMs();
        long tick=(Math.max(now,epoch)+1200-epoch)*60/1000+1;
        long at=epoch+(tick*1000+59)/60;
        long expires=clean?at+30000:write?at+24000+1200L*r.text().length():now+Math.min(remaining,banner?54000:32000);
        Cue c=new Cue(room,r.game(),r.turn(),r.id(),r.type(),r.targetUid(),uid,write?r.text():null,r.marker(),
                r.id().hashCode()&Integer.MAX_VALUE,at,expires,tick,r.rect(),List.copyOf(r.webcams()));
        ledger.put(c.id(),c);return c;
    }
    public record Spray(int game,String id,double x,double y,boolean stop) {}
    public record Jet(String roomId,int game,String id,String targetUid,double x,double y,boolean stop,long tick) {}
    private final Map<String,Long> sprays=new LinkedHashMap<>(64,.75f,true);
    // Short redundancy for an out-of-order or lost live water command. Keep
    // only accepted game actions, bounded by match count, tick and queue size.
    private final Map<String,Deque<Jet>> recent=new LinkedHashMap<>(16,.75f,true);
    public synchronized List<Jet> recentJets(MatchState m,long now){
        var jets=recent.get(m.getRoomId()+":"+m.getGameNumber());
        if(jets==null)return List.of();
        long from=(now-m.getSceneEpochMs())*60/1000-90;
        while(!jets.isEmpty()&&jets.getFirst().tick()<from)jets.removeFirst();
        return List.copyOf(jets);
    }
    public synchronized Jet spray(MatchState m,HotHatUser u,Spray r,long now){
        if(!m.isSabotageMode()||m.isPaused()||!m.isNeuroHuman(u.uid())||r.game()!=m.getGameNumber()
                ||!(r.x()>=0&&r.x()<=1&&r.y()>=0&&r.y()<=1))throw ApiException.of("WEAPON_INVALID",400);
        var c=current(m,now).stream().filter(v->v.id().equals(r.id())&&v.targetUid().equals(u.uid())
                &&now>=v.at()&&Set.of("wash","dance","write").contains(v.type()))
                .findFirst().orElseThrow(()->ApiException.of("WEAPON_NOT_ELIGIBLE",409));
        long last=sprays.getOrDefault(c.id(),0L);
        if(!r.stop()&&now-last<70)throw ApiException.of("WEAPON_NOT_ELIGIBLE",409);
        sprays.put(c.id(),now);
        if(sprays.size()>256)sprays.remove(sprays.keySet().iterator().next());
        long tick=(now+280-m.getSceneEpochMs())*60/1000+1;
        var jet=new Jet(m.getRoomId(),r.game(),c.id(),u.uid(),r.x(),r.y(),r.stop(),tick);
        var jets=recent.computeIfAbsent(m.getRoomId()+":"+r.game(),k->new ArrayDeque<>());
        if(recent.size()>256)recent.remove(recent.keySet().iterator().next());
        if(jets.size()>=96)jets.removeFirst();
        jets.addLast(jet);
        return jet;
    }
    public synchronized List<Cue> current(MatchState state,long now){
        var ledger=games.get(state.getRoomId()+":"+state.getGameNumber());
        if(ledger==null)return List.of();
        return ledger.values().stream().filter(c->now<c.expires()&&(Set.of("clean","write").contains(c.type())||
            (state.getPhase()==MatchPhase.ACTIVE&&Objects.equals(c.turn(),state.getTurnId())))).toList();
    }
}
