package ru.hothat.codeteam.api;

import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ru.hothat.codeteam.usecase.CodeTeamMatchReport;
import ru.hothat.config.HotHatUser;
import java.util.Map;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v2/room/{roomId}/code-team")
@PreAuthorize("hasRole('USER')")
public class CodeTeamMatchController {
    private final CodeTeamMatchReport reports;
    private final ru.hothat.codeteam.usecase.CodeTeamMatchAi ai;
    @PostMapping("/{game}/consent")
    public Map<String,Object> consent(@AuthenticationPrincipal HotHatUser user,@PathVariable String roomId,@PathVariable int game){return ai.consent(user,roomId,game);}
    @GetMapping("/{game}")
    public Map<String,Object> report(@AuthenticationPrincipal HotHatUser user,@PathVariable String roomId,@PathVariable int game){
        return reports.report(user,roomId,game);
    }
}
