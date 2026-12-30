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
    private record Slot(String first, Set<String> pair, String room, long until, boolean classic) {}
    public record Status(String state, String roomId, long seconds, boolean classic) {}
    private final ConcurrentHashMap<String,Slot> pending = new ConcurrentHashMap<>();

    private long clean() {
        long now = System.currentTimeMillis();
        pending.entrySet().removeIf(e -> e.getValue().until()<=now);
        return now;
    }

    @PreAuthorize("hasAnyRole('USER','GUEST')")
    @PostMapping("/solo")
    public Status solo(@AuthenticationPrincipal HotHatUser user) {
        return solo(user,false);
    }

    @PreAuthorize("hasAnyRole('USER','GUEST')")
    @PostMapping("/solo-classic")
    public Status soloClassic(@AuthenticationPrincipal HotHatUser user) {
        return solo(user,true);
    }

    private Status solo(HotHatUser user, boolean classic) {
        long now = clean();
        Slot slot = pending.compute("solo:"+classic+":"+user.uid(),(key,last) ->
                last!=null && last.until()>now ? last :
                new Slot(user.uid(),Set.of(user.uid()),classic?service.prepare(user,null,true):service.prepare(user,null),System.currentTimeMillis()+15000,classic));
        return new Status("ready",slot.room(),0,classic);
    }

    @GetMapping("/team")
    public Status check(@AuthenticationPrincipal HotHatUser user) { return team(user,"check"); }
    @PostMapping("/team")
    public Status ready(@AuthenticationPrincipal HotHatUser user) { return team(user,"ready"); }
    @PostMapping("/team-classic")
    public Status classicPair(@AuthenticationPrincipal HotHatUser user) { return team(user,"classic"); }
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
            if (!"ready".equals(action) && !"classic".equals(action)) return last;
            if (last==null) return new Slot(user.uid(),members,null,now+90000,"classic".equals(action));
            if (user.uid().equals(last.first())) return last;
            return new Slot(last.first(),members,last.classic()?service.prepare(user,last.first(),true):service.prepare(user,last.first()),System.currentTimeMillis()+90000,last.classic());
        });
        if (slot==null) return new Status("idle",null,0,false);
        String state=slot.room()!=null ? "ready" : user.uid().equals(slot.first()) ? "waiting" : "invited";
        return new Status(state,slot.room(),Math.max(0,(slot.until()-now+999)/1000),slot.classic());
    }
}
