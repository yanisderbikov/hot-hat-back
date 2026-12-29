package ru.hothat.ai;

import io.swagger.v3.oas.annotations.Hidden;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ru.hothat.config.HotHatUser;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.Map;

/** Only live guest sessions can reserve their own seat. Never accept ids from a client. */
@Hidden
@io.swagger.v3.oas.annotations.security.SecurityRequirement(name="Bearer")
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v2/practice/quick")
@PreAuthorize("hasRole('GUEST')")
public class GuestMatchController {
    private final PracticeRoomService rooms;
    private final Map<String,Long> waiting=new LinkedHashMap<>();
    private final Map<String,Ticket> assigned=new HashMap<>();
    private static final long GATHER_MS=8000L, PRESENCE_MS=15000L;
    private long deadline;
    private record Ticket(String room,int players,long until) {}
    public record Result(String state,String roomId,int players,long remainingMs) {}

    @PostMapping
    public synchronized Result join(@AuthenticationPrincipal HotHatUser user) {
        return enqueue(user.uid(), System.currentTimeMillis());
    }

    // First come, first served. Repeated polls renew a seat without moving it
    // to the back. Only complete pairs leave the queue, then draw partners.
    synchronized Result enqueue(String uid,long now){
        waiting.values().removeIf(until -> until<=now);
        assigned.values().removeIf(t -> t.until()<=now);
        if (waiting.size()<4) deadline=0;
        if (!assigned.containsKey(uid)) waiting.put(uid,now+PRESENCE_MS);
        int count=Math.min(10,waiting.size()/2*2);
        if (count>=4 && deadline==0) deadline=now+GATHER_MS;
        if (count==10 || (deadline>0 && now>=deadline)) {
            var players=new java.util.ArrayList<>(waiting.keySet().stream().limit(count).toList());
            java.util.Collections.shuffle(players.subList(1,count));
            var ticket=new Ticket(rooms.quick(players),count,now+90000);
            players.forEach(id->{waiting.remove(id); assigned.put(id,ticket);});
            deadline=0;
        }
        var match=assigned.get(uid);
        return match!=null ? new Result("ready",match.room(),match.players(),0)
                : new Result("waiting",null,waiting.size(),Math.max(0,deadline-now));
    }

    @DeleteMapping
    public synchronized Result leaveQueue(@AuthenticationPrincipal HotHatUser user) {
        waiting.remove(user.uid());
        if (waiting.size()<4) deadline=0;
        assigned.remove(user.uid());
        return new Result("idle",null,0,0);
    }
}
