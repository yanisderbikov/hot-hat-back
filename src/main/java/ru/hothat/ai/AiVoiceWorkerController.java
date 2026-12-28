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
    private final AiVoiceUsageService usage;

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
                              long backendOutputTokens,boolean finished,String errorCode) {}

    public record PreparationReport(int percent,String stage,String notes) {}

    @PostMapping("/preparation")
    public ResponseEntity<Map<String,Object>> preparation(@PathVariable String sessionId,
            @RequestHeader(value="X-HH-AI-WORKER-KEY",required=false) String secret,
            @RequestBody PreparationReport body){
        authenticate(secret);
        return ResponseEntity.ok(game.preparation(sessionId,body.percent(),body.stage(),body.notes()));
    }

    @GetMapping("/context")
    public ResponseEntity<Map<String,Object>> context(@PathVariable String sessionId,
            @RequestHeader(value="X-HH-AI-WORKER-KEY",required=false) String secret) {
        authenticate(secret);
        return ResponseEntity.ok(game.context(sessionId));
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
        return ResponseEntity.ok(usage.report(sessionId,body.voiceSeconds(),
                body.backendInputTokens(),body.backendOutputTokens(),
                body.finished(),body.errorCode()));
    }
}
