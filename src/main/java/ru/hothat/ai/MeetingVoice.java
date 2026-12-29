package ru.hothat.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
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
                && s.getTeamId()!=null && s.getTeamId().startsWith("meeting-");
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
    private AssistantStatus view(AiVoiceSession s){
        return new AssistantStatus(s.getBotUid(),cast(s).name(),s.getCreatedAt().plusSeconds(180).toEpochMilli());
    }
    @Schema(description="Подключённый голосовой помощник. Пустой объект, если помощника нет.")
    public record AssistantStatus(
        @Schema(description="Идентификатор помощника в звонке") String uid,
        @Schema(description="Имя персонажа") String name,
        @Schema(description="Когда помощник завершит разговор, Unix-время в мс") Long ends){}
    @Operation(summary="Показать активного помощника звонка")
    @GetMapping
    @PreAuthorize("hasRole('USER')")
    public AssistantStatus status(@Parameter(description="Идентификатор видеочата") @PathVariable String id,@AuthenticationPrincipal HotHatUser user){
        access.requireParticipant(id,user.uid());
        return active(id).map(this::view).orElseGet(()->new AssistantStatus(null,null,null));
    }
    @io.swagger.v3.oas.annotations.media.Schema(description="Персонаж для разговора в видеочате")
    public record Pick(@io.swagger.v3.oas.annotations.media.Schema(description="Код персонажа") String character){}
    @Operation(summary="Пригласить одного помощника в текущий видеочат")
    @PostMapping
    @PreAuthorize("hasRole('USER')")
    public synchronized AssistantStatus start(@Parameter(description="Идентификатор видеочата") @PathVariable String id,@AuthenticationPrincipal HotHatUser user,@RequestBody Pick pick){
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
    @Operation(summary="Отключить голосового помощника")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    @DeleteMapping
    @PreAuthorize("hasRole('USER')")
    public void stop(@Parameter(description="Идентификатор видеочата") @PathVariable String id,@AuthenticationPrincipal HotHatUser user){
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
    private String chat(List<ConferenceStore.MessageRow> messages,Map<String,String> names){
        return messages.stream().map(m->names.getOrDefault(m.senderUid(),"Участник")+": "+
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
        var messages=store.messages(id,24);
        out.put("discussion","Участники: "+String.join(", ",names.values())+"\n"+chat(messages,names));
        var updates=new ArrayList<Map<String,Object>>();
        for(var message:messages) {
            // Deliver all new events in order, even when a question follows a file immediately.
            if(message.createdAtMs()<s.getCreatedAt().toEpochMilli())continue;
            var event=new LinkedHashMap<String,Object>();
            event.put("id",message.id());
            event.put("text",trim(message.text(),600));
            if(message.fileKey()!=null && !message.fileKey().isBlank() && message.fileSize()>0
                    && message.fileSize()<=12582912 && trim(message.text(),48).startsWith("📎 Для помощника")){
                event.put("attachment",Map.of("url",files.presignView(message.fileKey()),
                    "type",Objects.toString(message.fileMime(),""),"name",trim(message.fileName(),120)));
            }
            updates.add(event);
        }
        out.put("updates",updates);
        return out;
    }

    // Only the same bot and the original group may recall a short text excerpt.
    private record Memory(String uid,Set<String> members,String excerpt,long until){}
    private final Map<String,Memory> recent=new ConcurrentHashMap<>();
    // Only the bot's audible reply. No microphone transcripts or file contents in the database.
    private final Map<String,Memory> publicReply=new ConcurrentHashMap<>();
    void remember(AiVoiceSession session,String answer) {
        if(!live(session)||answer==null||answer.isBlank())return;
        try {
            var group=names(access.requireHost(session.getRoomId().substring(5),session.getSpeakerUid()));
            publicReply.put(session.getSessionId(),new Memory(session.getBotUid(),Set.copyOf(group.keySet()),
                trim(answer,360),session.getCreatedAt().toEpochMilli()+180000));
        }catch(ApiException ignored){ /* meeting already closed */ }
    }
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=60000)
    public void forget(){publicReply.values().removeIf(m->m.until()<System.currentTimeMillis());recent.values().removeIf(m->m.until()<System.currentTimeMillis());}
    String recall(String room,String bot){
        var m=recent.get(room);
        if(m==null||!m.uid().equals(bot)||m.until()<System.currentTimeMillis())return "";
        var current=rooms.getPlayers(room).stream().map(p->p.getUid()).filter(id->!id.equals(bot)).collect(Collectors.toSet());
        if(!current.equals(m.members()))return "";
        return m.excerpt();
    }
    public void transfer(String id,HotHatUser host,String roomId,Set<String> group,AiVoiceSession s){
        var room=rooms.getById(roomId).orElseThrow();
        var team=saver.saveTeam(RoomTeam.builder().roomId(roomId).teamId("team-"+Ids.hex(8)).order(0).score(0)
            .memberUids(new ArrayList<>()).name("Искры").createdAt(Instant.now()).build());
        var order=new ArrayList<>(room.getTeamOrder());
        order.add(team.getTeamId());room.setTeamOrder(order);saver.save(room);
        var seated=seats.add(host,roomId,team.getTeamId(),cast(s).id());
        var actors=names(access.requireHost(id,host.uid()));
        var messages=store.messages(id,24).stream().filter(m->group.contains(m.senderUid())).toList();
        String excerpt=chat(messages,actors);
        var reply=publicReply.remove(s.getSessionId());
        if(reply!=null && reply.members().equals(group))excerpt+="\n"+cast(s).name()+" ранее ответил: "+reply.excerpt();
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
