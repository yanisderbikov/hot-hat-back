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
    private record Ticket(String room,long until) {}
    public record Result(String state,String roomId,int players) {}

    @PostMapping
    public synchronized Result join(@AuthenticationPrincipal HotHatUser user) {
        long now=System.currentTimeMillis();
        waiting.values().removeIf(until -> until<=now);
        assigned.values().removeIf(t -> t.until()<=now);
        String uid=user.uid();
        if (!assigned.containsKey(uid)) waiting.put(uid,now+15000);
        if (waiting.size()>=4) {
            var players=waiting.keySet().stream().limit(4).toList();
            var ticket=new Ticket(rooms.quick(players),System.currentTimeMillis()+90000);
            players.forEach(id->{waiting.remove(id); assigned.put(id,ticket);});
        }
        var match=assigned.get(uid);
        return match!=null ? new Result("ready",match.room(),4) : new Result("waiting",null,waiting.size());
    }

    @DeleteMapping
    public synchronized Result leaveQueue(@AuthenticationPrincipal HotHatUser user) {
        waiting.remove(user.uid());
        assigned.remove(user.uid());
        return new Result("idle",null,0);
    }
}
