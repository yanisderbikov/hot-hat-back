package ru.hothat.game.usecase;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.scheduling.annotation.Scheduled;
import ru.hothat.repository.GetterRoom;
import ru.hothat.ai.AiVoiceSeatPolicy;
import ru.hothat.config.ApiException;
import ru.hothat.game.domain.WeaponType;
import ru.hothat.model.room.Room;
import ru.hothat.service.game.GameRules;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import static ru.hothat.game.domain.WeaponType.*;

@Component @RequiredArgsConstructor @lombok.extern.slf4j.Slf4j
public class AiSabotageScheduler {
    private final GetterRoom rooms;
    private final UseWeaponUseCase shots;
    private final Map<String,Long> fired=new ConcurrentHashMap<>();
    private static final List<WeaponType> POOL=List.of(TOMATO,EGG,BANANA,FART,OBJECT,POOP,
            CROCODILE,NEGATIVE,MEME,VOICE_BOGDAN,VOICE_POTSYK,VOICE_SHIRIK,VOICE_VINI,
            VOICE_VITYA,VOICE_TORETTO,VOICE_DASHA,VOICE_GHOST,VOICE_APOZH,MASK_KIT_ZHIRIK);

    @Scheduled(fixedDelay=2100)
    public void tick(){
        long now=System.currentTimeMillis();
        fired.values().removeIf(end->end<now);
        for(Room room:rooms.getByPhase("active",100)){
            try{attack(room,now);}
            catch(RuntimeException e){log.warn("Bot shot skipped room={} cause={}",room.getId(),e.toString());}
        }
    }
    private void attack(Room r,long now){
        if(r.isClosed()||Boolean.TRUE.equals(r.getRanked())||Boolean.TRUE.equals(r.getGamePaused())
                ||!"sabotage".equals(r.getGameMode())||r.getTurnStartedAt()==null||r.getTurnId()==null
                ||r.getTeamRosters()==null||GameRules.currentTurnDeadline(r)<now+3500)return;
        long age=now-r.getTurnStartedAt().toEpochMilli();
        int seed=Math.floorMod(r.getTurnId().hashCode(),10000);
        if(age<7000+seed)return;
        String key=r.getId()+":"+r.getTurnId();
        int slot=fired.containsKey(key)?1:0;
        if(slot==1 && (age<31100+seed || fired.containsKey(key+":2")))return;
        var bots=new ArrayList<String>();
        for(String team:r.getTeamRosters().keySet())if(!team.equals(r.getCurrentTeamId()))
            GameRules.rosterForTeam(r,team).stream().filter(AiVoiceSeatPolicy::isAi).forEach(bots::add);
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
        var weapons=new ArrayList<>(POOL);
        Collections.shuffle(weapons);
        weapons.addAll(2,List.of(TOMATO,EGG,BANANA,FART));
        for(var weapon:weapons.subList(0,6)){
            try{
                if(shots.tryBotShot(r.getId(),r.getTurnId(),bots.get(0),weapon,slot)){
                    fired.put(slot==0?key:key+":2",now+180000);
                    return;
                }
            }catch(ApiException unavailable){ /* Respect ammo, cooldowns, phase and effect locks. */ }
        }
    }
}
