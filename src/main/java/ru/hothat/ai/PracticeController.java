package ru.hothat.ai;

import io.swagger.v3.oas.annotations.Hidden;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ru.hothat.config.HotHatUser;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Hidden
@io.swagger.v3.oas.annotations.security.SecurityRequirement(name="Bearer")
@RestController
@RequestMapping("/api/v2/practice")
@PreAuthorize("hasRole('USER')")
@RequiredArgsConstructor
public class PracticeController {
    private final PracticeRoomService service;
    // One short-lived rendezvous per pair. No token or email is retained.
    private record Slot(String first, Set<String> pair, String room, long until) {}
    public record Status(String state, String roomId, long seconds) {}
    private final ConcurrentHashMap<String,Slot> pending = new ConcurrentHashMap<>();

    private long clean() {
        long now = System.currentTimeMillis();
        pending.entrySet().removeIf(e -> e.getValue().until()<=now);
        return now;
    }

    @PreAuthorize("hasAnyRole('USER','GUEST')")
    @PostMapping("/solo")
    public Status solo(@AuthenticationPrincipal HotHatUser user) {
        long now = clean();
        Slot slot = pending.compute("solo:"+user.uid(),(key,last) ->
                last!=null && last.until()>now ? last :
                new Slot(user.uid(),Set.of(user.uid()),service.prepare(user,null),System.currentTimeMillis()+15000));
        return new Status("ready",slot.room(),0);
    }

    @GetMapping("/team")
    public Status check(@AuthenticationPrincipal HotHatUser user) { return team(user,"check"); }
    @PostMapping("/team")
    public Status ready(@AuthenticationPrincipal HotHatUser user) { return team(user,"ready"); }
    @DeleteMapping("/team")
    public Status cancel(@AuthenticationPrincipal HotHatUser user) { return team(user,"cancel"); }

    private Status team(HotHatUser user,String action) {
        long now=clean();
        var pair=service.activePair(user.uid());
        var members=Set.copyOf(pair.memberUids());
        Slot slot=pending.compute("pair:"+pair.teamId(),(key,last)-> {
            if (last!=null && (!members.equals(last.pair()) || last.until()<=now)) last=null;
            if (last!=null && last.room()!=null) return last;
            if ("cancel".equals(action)) return last!=null && user.uid().equals(last.first()) ? null : last;
            if (!"ready".equals(action)) return last;
            if (last==null) return new Slot(user.uid(),members,null,now+90000);
            if (user.uid().equals(last.first())) return last;
            return new Slot(last.first(),members,service.prepare(user,last.first()),System.currentTimeMillis()+90000);
        });
        if (slot==null) return new Status("idle",null,0);
        String state=slot.room()!=null ? "ready" : user.uid().equals(slot.first()) ? "waiting" : "invited";
        return new Status(state,slot.room(),Math.max(0,(slot.until()-now+999)/1000));
    }
}
