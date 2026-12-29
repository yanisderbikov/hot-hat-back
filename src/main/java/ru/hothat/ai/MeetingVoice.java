package ru.hothat.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ru.hothat.common.livekit.LiveKitClient;
import ru.hothat.conference.store.ConferenceFileStorage;
import ru.hothat.conference.store.ConferenceStore;
import ru.hothat.conference.usecase.ConferenceAccess;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;
import ru.hothat.model.room.RoomTeam;
import ru.hothat.profile.spi.PlayerCardPort;
import ru.hothat.repository.GetterRoom;
import ru.hothat.repository.SaverRoom;
import ru.hothat.util.Ids;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/** No second LiveKit room. The meeting uses one metered, tool-free seat. */
@io.swagger.v3.oas.annotations.security.SecurityRequirement(name="Bearer")
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v2/conference/{id}/assistant")
public class MeetingVoice {
    private final ConferenceAccess access;
    private final ConferenceStore store;
    private final ConferenceFileStorage files;
    private final PlayerCardPort cards;
    private final AiVoiceUsageService usage;
    private final LiveKitClient livekit;
    private final ObjectMapper mapper;
    private final GetterRoom rooms;
    private final SaverRoom saver;
    private final AiVoiceSeatService seats;
    private final org.springframework.transaction.PlatformTransactionManager transactions;
    @Value("${hot-hat.gpt-live.enabled:false}") private boolean enabled;
    @Value("${hot-hat.gpt-live.dispatch-enabled:false}") private boolean dispatch;
    @Value("${hot-hat.gpt-live.worker-secret:}") private String secret;

    static boolean meeting(AiVoiceSession s){
        return s.getRoomId()!=null && s.getRoomId().startsWith("conf-") && "smalltalk".equals(s.getMode())
                && s.getTeamId().startsWith("meeting-");
    }
    static boolean live(AiVoiceSession s){
        return meeting(s) && List.of("running","pending").contains(s.getStatus())
            && s.getCreatedAt().plusSeconds(180).isAfter(Instant.now());
    }
    private static AiVoiceCharacters.Character cast(AiVoiceSession s){
        return AiVoiceCharacters.byId(s.getTeamId().substring(8));
    }
    public Optional<AiVoiceSession> active(String id){
        return usage.activeSessions().stream().filter(s->("conf-"+id).equals(s.getRoomId()) && live(s)).findFirst();
    }
    private Map<String,Object> view(AiVoiceSession s){
        return Map.of("uid",s.getBotUid(),"name",cast(s).name(),"ends",s.getCreatedAt().plusSeconds(180).toEpochMilli());
    }
    @GetMapping
    @PreAuthorize("hasRole('USER')")
    public Map<String,Object> status(@PathVariable String id,@AuthenticationPrincipal HotHatUser user){
        access.requireParticipant(id,user.uid());
        return active(id).map(this::view).orElseGet(Map::of);
    }
    @io.swagger.v3.oas.annotations.media.Schema(description="Персонаж для разговора в видеочате")
    public record Pick(@io.swagger.v3.oas.annotations.media.Schema(description="Код персонажа") String character){}
    @PostMapping
    @PreAuthorize("hasRole('USER')")
    public synchronized Map<String,Object> start(@PathVariable String id,@AuthenticationPrincipal HotHatUser user,@RequestBody Pick pick){
        access.requireHost(id,user.uid());
        if(!enabled||!dispatch||secret==null||secret.length()<32) throw ApiException.of("AI_DISABLED",503);
        var c=AiVoiceCharacters.byId(pick.character());
        if("zhirik".equals(c.id()))throw ApiException.of("AI_PARODY_OWNER_TEST_ONLY",403);
        var current=active(id);
        if(current.isPresent())return view(current.get());
        var s=usage.reserve("conf-"+id,0,"meeting-"+c.id(),AiVoiceSeatPolicy.PREFIX+Ids.hex(9),"meeting:"+UUID.randomUUID(),user.uid());
        try {
            String meta=mapper.writeValueAsString(Map.of("sessionId",s.getSessionId(),"roomId",s.getRoomId(),
                "gameNumber",0,"botUid",s.getBotUid(),"mode","meeting","maxSessionSeconds",180));
            String did=Objects.toString(livekit.createAiDispatch(s.getRoomId(),meta).get("id"),"");
            if(did.isBlank())throw new IllegalStateException();
            usage.markDispatched(s.getSessionId(),did);
            return view(s);
        } catch(Exception e){
            usage.failDispatch(s.getSessionId(),"MEETING_DISPATCH_FAILED");
            throw ApiException.of("AI_DISPATCH_FAILED",503);
        }
    }
    @DeleteMapping
    @PreAuthorize("hasRole('USER')")
    public void stop(@PathVariable String id,@AuthenticationPrincipal HotHatUser user){
        access.requireHost(id,user.uid());
        active(id).ifPresent(this::end);
    }
    private void end(AiVoiceSession s){
        usage.beginStopping(s.getSessionId());
        try{livekit.deleteAiDispatch(s.getRoomId(),s.getLivekitDispatchId());usage.dispatchRemoved(s.getSessionId());}
        catch(RuntimeException ignored){ /* reconciled by scheduler */ }
    }
    private Map<String,String> names(ConferenceAccess.Opened opened){
        Set<String> ids=opened.participants().stream().map(m->m.uid()).collect(Collectors.toSet());
        var found=cards.cards(ids);
        var names=new LinkedHashMap<String,String>();
        for(String uid:ids)names.put(uid,found.containsKey(uid)?Objects.toString(found.get(uid).nickname(),"Игрок"):"Гость");
        return names;
    }
    private static String trim(String text,int length){
        if(text==null)return "";
        return text.substring(0,Math.min(length,text.length()));
    }
    private String chat(String id,Map<String,String> names){
        return store.messages(id,16).stream().map(m->names.getOrDefault(m.senderUid(),"Участник")+": "+
            trim(m.text(),350)+" "+trim(m.fileName(),96)).collect(Collectors.joining("\n"));
    }
    Map<String,Object> context(AiVoiceSession s){
        if(!live(s))throw ApiException.of("AI_SESSION_ENDED",409);
        String id=s.getRoomId().substring(5);
        var names=names(access.requireHost(id,s.getSpeakerUid()));
        var c=cast(s);
        Map<String,Object> out=new LinkedHashMap<>();
        out.put("botUid",s.getBotUid());out.put("humanUid",s.getSpeakerUid());out.put("humanSeats",names.keySet());
        out.put("characterId",c.id());out.put("characterName",c.name());out.put("personality",c.personality());out.put("voice",c.voice());
        out.put("mode","meeting");out.put("gameNumber",0);out.put("awardCast",List.of(view(s)));
        out.put("awardUntil",s.getCreatedAt().plusSeconds(180).toEpochMilli());
        out.put("discussion","Участники: "+String.join(", ",names.values())+"\n"+chat(id,names));
        var messages=store.messages(id,16);
        if(!messages.isEmpty()){
            var last=messages.get(messages.size()-1);
            out.put("latestId",last.id());out.put("latest",trim(last.text(),600));
            if(last.fileKey()!=null&&!last.fileKey().isBlank() && last.fileSize()>0 && last.fileSize()<=12582912){
                out.put("attachment",Map.of("url",files.presignView(last.fileKey()),"type",Objects.toString(last.fileMime(),""),
                    "name",trim(last.fileName(),120),"sender",last.senderUid()));
            }
        }
        return out;
    }

    // Only the same bot and the original group may recall a short text excerpt.
    private record Memory(String uid,Set<String> members,String excerpt,long until){}
    private final Map<String,Memory> recent=new ConcurrentHashMap<>();
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=60000)
    public void forget(){recent.values().removeIf(m->m.until()<System.currentTimeMillis());}
    String recall(String room,String bot){
        var m=recent.get(room);
        if(m==null||!m.uid().equals(bot)||m.until()<System.currentTimeMillis())return "";
        if(rooms.getPlayers(room).stream().anyMatch(p->!m.members().contains(p.getUid())&&!p.getUid().equals(bot)))return "";
        return m.excerpt();
    }
    public void transfer(String id,HotHatUser host,String roomId,Set<String> group,AiVoiceSession s){
        var room=rooms.getById(roomId).orElseThrow();
        var team=saver.saveTeam(RoomTeam.builder().roomId(roomId).teamId("team-"+Ids.hex(8)).order(0).score(0)
            .memberUids(new ArrayList<>()).name("Искры").createdAt(Instant.now()).build());
        var order=new ArrayList<>(room.getTeamOrder());
        order.add(team.getTeamId());room.setTeamOrder(order);saver.save(room);
        var seated=seats.add(host,roomId,team.getTeamId(),cast(s).id());
        String excerpt=chat(id,names(access.requireHost(id,host.uid())));
        recent.put(roomId,new Memory((String)seated.get("uid"),Set.copyOf(group),
            excerpt.substring(Math.max(0,excerpt.length()-900)),System.currentTimeMillis()+1800000L));
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
            new org.springframework.transaction.support.TransactionSynchronization(){
                @Override public void afterCommit(){
                    var tx=new org.springframework.transaction.support.TransactionTemplate(transactions);
                    tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    tx.executeWithoutResult(status -> end(s));
                }
            });
    }
}
