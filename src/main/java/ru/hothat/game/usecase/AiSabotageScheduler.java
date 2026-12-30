package ru.hothat.game.usecase;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.scheduling.annotation.Scheduled;
import ru.hothat.repository.GetterRoom;
import ru.hothat.ai.AiVoiceSeatPolicy;
import ru.hothat.config.ApiException;
import ru.hothat.game.domain.WeaponType;
import ru.hothat.model.room.Room;


import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import static ru.hothat.game.domain.WeaponType.*;

@Component @RequiredArgsConstructor @lombok.extern.slf4j.Slf4j
public class AiSabotageScheduler {
    private final GetterRoom rooms;
    private final UseWeaponUseCase shots;
    private final Map<String,Long> fired=new ConcurrentHashMap<>();
    @org.springframework.beans.factory.annotation.Autowired
    private ru.hothat.game.api.CampTimeline camp;
    @org.springframework.beans.factory.annotation.Autowired
    private ru.hothat.game.store.MatchStore matches;
    private static final List<WeaponType> POOL=ru.hothat.game.domain.WeaponRegistry.all().stream()
            .filter(w->GetWeaponCatalogUseCase.visible(w.type()) && !w.ownerOnly())
            .map(ru.hothat.game.domain.Weapon::type).toList();
    static boolean playable(WeaponType type){return type!=null && POOL.contains(type);}
    private final Map<String,Deque<WeaponType>> bags=new LinkedHashMap<>(16,.75f,true);
    private Deque<WeaponType> bag(String id){
        var bag=bags.computeIfAbsent(id,k->new ArrayDeque<>());
        if(bags.size()>256)bags.remove(bags.keySet().iterator().next());
        if(bag.isEmpty()){
            var items=new ArrayList<>(POOL);
            Collections.shuffle(items);
            bag.addAll(items);
        }
        return bag;
    }

    @Scheduled(fixedDelay=2100)
    public void tick(){
        long now=System.currentTimeMillis();
        fired.values().removeIf(end->end<now);
        for(Room room:rooms.getByPhase("active",100)){
            try{attack(room,now);}
            catch(RuntimeException e){log.warn("Bot shot skipped room={} cause={}",room.getId(),e.toString());}
        }
    }
    private synchronized void attack(Room r,long now){
        if(r.isClosed()||Boolean.TRUE.equals(r.getRanked())||Boolean.TRUE.equals(r.getGamePaused())
                ||!"sabotage".equals(r.getGameMode())||r.getTurnStartedAt()==null||r.getTurnId()==null
                ||r.getTeamRosters()==null)return;
        long age=now-r.getTurnStartedAt().toEpochMilli();
        int seed=Math.floorMod(r.getTurnId().hashCode(),10000);
        double seconds=r.getTurnDurationSeconds()!=null?r.getTurnDurationSeconds():
                (r.getTurnDuration()==null?60:r.getTurnDuration());
        if(age+3500>=Math.round(seconds*1000) || age<Math.min(7000+seed,Math.max(1200,seconds*300)))return;
        String key=r.getId()+":"+r.getTurnId();
        int slot=fired.containsKey(key)?1:0;
        if(slot==1 && (age<31100+seed || fired.containsKey(key+":2")))return;
        var bots=new ArrayList<String>();
        for(String team:r.getTeamRosters().keySet())if(!team.equals(r.getCurrentTeamId()))
            ru.hothat.util.Json.list(r.getTeamRosters().get(team)).stream().map(Object::toString).filter(AiVoiceSeatPolicy::isAi).forEach(bots::add);
        if(bots.isEmpty())return;
        if(slot==1 && seed%5!=0){
            int active=0,highest=0;
            for(var t:rooms.getTeams(r.getId())){
                int score=Objects.requireNonNullElse(t.getScore(),0);
                if(t.getTeamId().equals(r.getCurrentTeamId()))active=score;
                else highest=Math.max(highest,score);
            }
            if(active<highest+3)return;
        }
        Collections.shuffle(bots);
        if(slot==0 && camp!=null && seed%4==0){
            try{
                if(camp.botMove(matches.read(r.getId()),r.getTurnId(),bots.get(0),seed/4,now)){
                    fired.put(key,now+180000);
                    return;
                }
            }catch(ApiException unavailable){ /* occupied camera → try the ordinary inventory */ }
        }
        var weapons=bag(r.getId()+":"+r.getGameNumber());
        for(int attempt=0;attempt<Math.min(weapons.size(),6);attempt++){
            var weapon=weapons.removeFirst();
            try{
                if(shots.tryBotShot(r.getId(),r.getTurnId(),bots.get(attempt%bots.size()),weapon,slot)){
                    fired.put(slot==0?key:key+":2",now+180000);
                    return;
                }
            }catch(ApiException unavailable){ /* keep this item for another turn */ }
            weapons.addLast(weapon);
        }
        // If only locked or spent items remain, do not starve the next cycle.
        if(weapons.size()<=6)weapons.clear();
    }
}
