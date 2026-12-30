package ru.hothat.ai;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import ru.hothat.config.ApiException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

/**
 * Machine-only endpoint. Never give the worker secret to browsers.
 * PermitAll in WebSecurityConfig applies ONLY to this path, with a separate
 * constant-time server secret check before any game or paid usage operation.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v2/machine/gpt-live/{sessionId}")
public class AiVoiceWorkerController {
    private final AiVoiceGameService game;
    @org.springframework.beans.factory.annotation.Autowired private MeetingVoice meetings;
    private final AiVoiceUsageService usage;
    @org.springframework.beans.factory.annotation.Autowired
    private ru.hothat.testbot.api.VoiceModelGateway voices;

    @io.swagger.v3.oas.annotations.Hidden
    @PostMapping(value="/voice/{eventId}/{op}",consumes="application/octet-stream")
    public ResponseEntity<byte[]> botVoice(@PathVariable String sessionId,@PathVariable String eventId,
            @PathVariable String op,@RequestParam String stream,@RequestParam int rate,@RequestParam int seq,
            @RequestHeader(value="X-HH-AI-WORKER-KEY",required=false) String secret,
            jakarta.servlet.http.HttpServletRequest request)throws java.io.IOException{
        authenticate(secret);
        long length=request.getContentLengthLong();
        if(length<0||length>76800)throw ApiException.of("RVC_INVALID_BLOCK",400);
        String profile=eventId.startsWith("callfx-") ? meetings.voiceFor(sessionId,eventId) : game.voiceForSession(sessionId,eventId);
        byte[] data=request.getInputStream().readNBytes((int)length+1);
        if(data.length!=length)throw ApiException.of("RVC_INVALID_BLOCK",400);
        return voices.botVoice(sessionId,eventId,profile,stream,rate,seq,data,op);
    }

    @Value("${hot-hat.gpt-live.worker-secret:}")
    private String workerSecret;

    private void authenticate(String supplied) {
        if(workerSecret==null || workerSecret.length()<32 || supplied==null ||
                !MessageDigest.isEqual(
                    workerSecret.getBytes(StandardCharsets.UTF_8),
                    supplied.getBytes(StandardCharsets.UTF_8))) {
            throw ApiException.of("AI_WORKER_UNAUTHORIZED",403);
        }
    }

    @Schema(description="Реплика из голосовой сессии, привязанная к ходу и карточке")
    public record SpeechRequest(
            @Schema(description="Идентификатор напарника, если распознана его речь")
            String speakerUid,
            @Schema(description="Завершённая реплика на языке игры")
            String transcript,
            @Schema(description="Уникальный идентификатор действия для защиты от повторного зачёта")
            String actionId,
            @Schema(description="Идентификатор хода, в котором началась реплика")
            String turnId,
            @Schema(description="Число уже закрытых карточек в этом ходу на момент реплики")
            Integer cardRevision) {}
    public record ExplainerApprovalRequest(
            String speakerUid,String transcript,String approvalText,
            String turnId,int cardRevision,String actionId) {}
    public record UsageReport(double voiceSeconds,long backendInputTokens,
                              long backendOutputTokens,boolean finished,String errorCode,
                              @Schema(description="Последняя публичная реплика самого помощника. Только для видеочата.") String publicReply) {}

    public record PreparationReport(int percent,String stage,String notes) {}

    @PostMapping("/preparation")
    public ResponseEntity<Map<String,Object>> preparation(@PathVariable String sessionId,
            @RequestHeader(value="X-HH-AI-WORKER-KEY",required=false) String secret,
            @RequestBody PreparationReport body){
        authenticate(secret);
        return ResponseEntity.ok(game.preparation(sessionId,body.percent(),body.stage(),body.notes()));
    }

    @org.springframework.beans.factory.annotation.Autowired
    private AwardVoices awards;

    @io.swagger.v3.oas.annotations.Hidden
    @PostMapping("/awards/{kind}")
    public Map<String,Object> awards(@PathVariable String sessionId,@PathVariable String kind,
                 @RequestHeader(value="X-HH-AI-WORKER-KEY",required=false) String secret){
        authenticate(secret);
        return awards.floor(sessionId,kind);
    }
    @GetMapping("/context")
    public ResponseEntity<Map<String,Object>> context(@PathVariable String sessionId,
            @RequestHeader(value="X-HH-AI-WORKER-KEY",required=false) String secret) {
        authenticate(secret);
        var s=usage.byId(sessionId).filter(MeetingVoice::meeting);
        if(s.isPresent())return ResponseEntity.ok(meetings.context(s.get()));
        var view=game.context(sessionId);
        var memory=meetings.recall(String.valueOf(view.get("roomId")),String.valueOf(view.get("botUid")));
        if(!memory.isEmpty())view.put("meetingMemory",memory);
        return ResponseEntity.ok(view);
    }

    @PostMapping("/choose-explainer")
    public ResponseEntity<Map<String,Object>> choose(@PathVariable String sessionId,
            @RequestHeader(value="X-HH-AI-WORKER-KEY",required=false) String secret) {
        authenticate(secret);
        return ResponseEntity.ok(game.aiChoosesToExplain(sessionId));
    }

    @PostMapping("/heard")
    public ResponseEntity<Map<String,Object>> heard(@PathVariable String sessionId,
            @RequestHeader(value="X-HH-AI-WORKER-KEY",required=false) String secret,
            @RequestBody SpeechRequest body) {
        authenticate(secret);
        return ResponseEntity.ok(game.observedSpeech(sessionId,body.speakerUid(),
                body.transcript(),body.actionId(),body.turnId(),body.cardRevision()));
    }

    @PostMapping("/approve-human-guess")
    public ResponseEntity<Map<String,Object>> approveHumanGuess(
            @PathVariable String sessionId,
            @RequestHeader(value="X-HH-AI-WORKER-KEY",required=false) String secret,
            @RequestBody ExplainerApprovalRequest body) {
        authenticate(secret);
        return ResponseEntity.ok(game.assistantApprovesHumanGuess(
                sessionId,body.speakerUid(),body.transcript(),
                body.approvalText(),body.turnId(),body.cardRevision(),
                body.actionId()));
    }

    @PostMapping("/duet-guesser-spoke")
    public ResponseEntity<Map<String,Object>> duetGuesserSpoke(@PathVariable String sessionId,
            @RequestHeader(value="X-HH-AI-WORKER-KEY",required=false) String secret,
            @RequestBody SpeechRequest body) {
        authenticate(secret);
        return ResponseEntity.ok(game.guessedByDuetVoice(sessionId,
                body.transcript(),body.actionId(),body.turnId(),body.cardRevision()));
    }

    @PostMapping("/skip")
    public ResponseEntity<Map<String,Object>> skip(@PathVariable String sessionId,
            @RequestHeader(value="X-HH-AI-WORKER-KEY",required=false) String secret,
            @RequestBody SpeechRequest body) {
        authenticate(secret);
        return ResponseEntity.ok(game.skipOnHumanRequest(sessionId,body.speakerUid(),
                body.transcript(),body.actionId(),body.turnId(),body.cardRevision()));
    }

    @PostMapping("/usage")
    public ResponseEntity<Map<String,Object>> report(@PathVariable String sessionId,
            @RequestHeader(value="X-HH-AI-WORKER-KEY",required=false) String secret,
            @RequestBody UsageReport body) {
        authenticate(secret);
        if(body.publicReply()!=null&&!body.publicReply().isBlank())
            usage.byId(sessionId).filter(MeetingVoice::meeting).ifPresent(s->meetings.remember(s,body.publicReply()));
        return ResponseEntity.ok(usage.report(sessionId,body.voiceSeconds(),
                body.backendInputTokens(),body.backendOutputTokens(),
                body.finished(),body.errorCode()));
    }
}
