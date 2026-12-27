package ru.hothat.game.api;

import io.swagger.v3.oas.annotations.Hidden;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;
import ru.hothat.game.domain.SabotageEvent;
import ru.hothat.game.store.MatchStore;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded short-term replay for reconnects and dropped LiveKit data packets.
 * No camera, speech or secret word is persisted. The opaque scene payload is
 * never interpreted as an authoritative match action. Sender comes from auth.
 */
@RestController
@io.swagger.v3.oas.annotations.security.SecurityRequirement(name = "Bearer")
@RequiredArgsConstructor
@Hidden
@RequestMapping("/api/v2/game/{roomId}/scene")
public class RoomSceneController {
    private final MatchStore matches;
    private final CampTimeline timeline;
    private final com.fasterxml.jackson.databind.ObjectMapper mapper;
    private final org.springframework.context.ApplicationEventPublisher publisher;

    @PostMapping("/camp")
    @PreAuthorize("@gameAuthz.isPlayer(#roomId)")
    public CampTimeline.Cue schedule(@AuthenticationPrincipal HotHatUser user,@PathVariable String roomId,
                                    @RequestBody CampTimeline.Request request) throws com.fasterxml.jackson.core.JsonProcessingException {
        var cue=timeline.reserve(matches.read(roomId),user,request,clock.millis());
        publisher.publishEvent(new ru.hothat.realtime.spi.RealtimeEvents.CampCue(roomId,mapper.writeValueAsString(cue)));
        return cue;
    }
    @PostMapping("/water")
    @PreAuthorize("@gameAuthz.isPlayer(#roomId)")
    public CampTimeline.Jet water(@AuthenticationPrincipal HotHatUser user,@PathVariable String roomId,
                                    @RequestBody CampTimeline.Spray request) throws com.fasterxml.jackson.core.JsonProcessingException {
        var jet=timeline.spray(matches.read(roomId),user,request,clock.millis());
        publisher.publishEvent(new ru.hothat.realtime.spi.RealtimeEvents.CampCue(roomId,mapper.writeValueAsString(jet)));
        return jet;
    }
    private final Clock clock;
    private final AtomicLong sequence = new AtomicLong(System.currentTimeMillis());
    private final Map<String,Feed> feeds = new LinkedHashMap<>(16,.75f,true);
    public record Publish(int game, String kind, String to, String payload) {}
    public record Frame(long seq, long at, String uid, String kind, String to, String payload) {}
    // Both stamps are in the same clock domain as the scene epoch. Clients
    // can remove time spent waiting for the match store from round-trip time.
    public record Update(long cursor, List<Frame> frames, List<SabotageEvent> events,
                         List<CampTimeline.Cue> cues, long epoch, long receivedMs,
                         long serverNowMs, List<CampTimeline.Jet> jets) {}
    private static final class Feed {
        final Deque<Frame> actions = new ArrayDeque<>();
        final Map<String,Frame> latest = new HashMap<>();
        final Map<String,Long> last = new HashMap<>();
        void expire(long now) {
            actions.removeIf(f -> now-f.at()>90000);
            latest.values().removeIf(f -> now-f.at()>(f.kind().equals("world")?9000:4000));
            last.values().removeIf(t -> now-t>10000);
        }
    }
    @PostMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("@gameAuthz.isPlayer(#roomId)")
    public void publish(@AuthenticationPrincipal HotHatUser user, @PathVariable String roomId,@RequestBody Publish packet){
        String kind=packet.kind();
        boolean action="action".equals(kind);
        if((!action&&!"world".equals(kind)&&!"portrait".equals(kind))||packet.payload()==null
            ||packet.payload().length()>(action?4096:"world".equals(kind)?64000:15500)
            ||(packet.to()!=null&&packet.to().length()>140))throw ApiException.of("WEAPON_INVALID",400);
        var state=matches.read(roomId);
        if(!state.getPhase().live()||!state.isNeuroHuman(user.uid())||state.getGameNumber()!=packet.game())
            throw ApiException.of("PLAYER_NOT_FOUND",403);
        long now=clock.millis();
        String key=roomId+":"+packet.game(),sender=user.uid()+":"+kind;
        synchronized(feeds){
            Feed feed=feeds.computeIfAbsent(key,k->new Feed());
            if(feeds.size()>128)feeds.remove(feeds.keySet().iterator().next());
            feed.expire(now);
            long interval=action?0:kind.equals("world")?600:350;
            if(now-feed.last.getOrDefault(sender,0L)<interval)return;
            feed.last.put(sender,now);
            Frame frame=new Frame(sequence.incrementAndGet(),now,user.uid(),kind,packet.to(),packet.payload());
            if(action){
                if(feed.actions.size()>=64)feed.actions.removeFirst();
                feed.actions.addLast(frame);
            }else if(feed.latest.size()<16||feed.latest.containsKey(sender))feed.latest.put(sender,frame);
        }
    }

    @GetMapping
    @PreAuthorize("@gameAuthz.isMemberOrSpectator(#roomId)")
    public Update poll(@AuthenticationPrincipal HotHatUser user,@PathVariable String roomId,
                       @RequestParam int game,@RequestParam(defaultValue="0") long after){
        long received=clock.millis();
        var state=matches.read(roomId);
        long now=clock.millis();
        if(!state.getPhase().live()||state.getGameNumber()!=game)return new Update(0,List.of(),List.of(),List.of(),0,received,now,List.of());
        var events=state.getRecentEvents().stream().filter(e->e.gameNumber()==game&&e.visibleTo(user.uid())
            &&!SabotageEvent.RECORD_TYPE.equals(e.type())&&e.createdAtMs()+Math.max(3000,e.durationMs())>now
            &&(state.getTurnStartedAtMs()==null||state.getTurnStartedAtMs()<=e.createdAtMs())).toList();
        var cues=timeline.current(state,now);
        var jets=timeline.recentJets(state,now);
        synchronized(feeds){
            long cursor=sequence.get();
            long since=after>cursor?0:after;
            Feed feed=feeds.get(roomId+":"+game);
            if(feed==null)return new Update(cursor,List.of(),events,cues,state.getSceneEpochMs(),received,clock.millis(),jets);
            feed.expire(now);
            var frames=java.util.stream.Stream.concat(feed.latest.values().stream(),feed.actions.stream())
                .filter(f->f.seq()>since&&!user.uid().equals(f.uid())&&
                    (f.to()==null||f.to().isEmpty()||user.uid().equals(f.to())))
                .sorted(Comparator.comparingLong(Frame::seq)).toList();
            return new Update(cursor,frames,events,cues,state.getSceneEpochMs(),received,clock.millis(),jets);
        }
    }
}
