package ru.hothat.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import ru.hothat.common.livekit.LiveKitClient;
import ru.hothat.model.room.Room;
import ru.hothat.model.room.RoomPlayer;
import ru.hothat.repository.GetterRoom;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** The voice worker must be explicitly dispatched for the current AI team. */
class AiVoiceDispatchSchedulerTest {
    private static final String ROOM_ID="hat-1234567890abcdef";
    private static final String HUMAN="human-1";
    private static final String BOT="ai-gpt-live-1234567890abcdef12";
    private static final String TEAM="team-1";

    private final GetterRoom rooms=mock(GetterRoom.class);
    private final AiVoiceUsageService usage=mock(AiVoiceUsageService.class);
    private final LiveKitClient livekit=mock(LiveKitClient.class);
    private final AiVoiceDispatchScheduler scheduler=
            new AiVoiceDispatchScheduler(rooms,usage,livekit,new ObjectMapper());

    private Room activeRoom(){
        return Room.builder()
                .id(ROOM_ID).phase("turnIntro").gameNumber(1)
                .ranked(false).gamePaused(false).currentTeamId(TEAM)
                .teamRosters(Map.of(TEAM,List.of(HUMAN,BOT)))
                .build();
    }

    private void enable(){
        ReflectionTestUtils.setField(scheduler,"featureEnabled",true);
        ReflectionTestUtils.setField(scheduler,"dispatchEnabled",true);
        ReflectionTestUtils.setField(scheduler,"workerSecret","this_is_a_sufficiently_long_private_worker_key");
    }

    @Test
    void onlyReferencePreparationMayStillWarmAfter205Seconds() {
        enable();
        var setup=Room.builder().id(ROOM_ID).phase("setup").gameNumber(0).build();
        when(rooms.getById(ROOM_ID)).thenReturn(Optional.of(setup));
        for(String uid:List.of(HUMAN,BOT))
            when(rooms.getPlayer(ROOM_ID,uid)).thenReturn(Optional.of(RoomPlayer.builder().uid(uid).build()));
        AiVoiceSession s=AiVoiceSession.builder().sessionId("ai_warm").roomId(ROOM_ID)
                .gameNumber(0).mode("smalltalk").status("running").botUid(BOT).speakerUid(HUMAN)
                .turnKey("smalltalk:prepare:123").startedAt(java.time.Instant.now().minusSeconds(211)).build();
        when(usage.activeSessions()).thenReturn(List.of(s));
        scheduler.reconcile();
        verify(usage,never()).beginStopping(anyString());
        s.setTurnKey("smalltalk:123");
        scheduler.reconcile();
        verify(usage,times(1)).beginStopping("ai_warm");
        s.setTurnKey("smalltalk:prepare:123");
        s.setStartedAt(java.time.Instant.now().minusSeconds(301));
        scheduler.reconcile();
        verify(usage,times(2)).beginStopping("ai_warm");
    }

    @Test
    void dispatchesVoiceWhenAiHumanPairIsTheCurrentTeam() {
        enable();
        when(rooms.getByPhase("turnIntro",100)).thenReturn(List.of(activeRoom()));
        when(rooms.getByPhase("active",100)).thenReturn(List.of());
        when(rooms.getPlayer(ROOM_ID,HUMAN))
                .thenReturn(Optional.of(RoomPlayer.builder().uid(HUMAN).roomId(ROOM_ID)
                        .teamId(TEAM).isTestBot(false).build()));
        when(rooms.getPlayer(ROOM_ID,BOT))
                .thenReturn(Optional.of(RoomPlayer.builder().uid(BOT).roomId(ROOM_ID)
                        .teamId(TEAM).isTestBot(true).build()));
        when(usage.activeSessions()).thenReturn(List.of());
        when(usage.reserve(eq(ROOM_ID),eq(1),eq(TEAM),eq(BOT),anyString()))
                .thenReturn(AiVoiceSession.builder().sessionId("ai_session_one")
                        .status("pending").build());
        when(livekit.createAiDispatch(eq(ROOM_ID),anyString()))
                .thenReturn(Map.of("id","dispatch-1"));

        scheduler.reconcile();

        verify(livekit).createAiDispatch(eq(ROOM_ID),argThat(s ->
                s.contains("ai_session_one") && s.contains(BOT) &&
                        s.contains("\"maxSessionSeconds\":180")));
        verify(usage).markDispatched("ai_session_one","dispatch-1");
    }

    @Test
    void failedSoloSessionCanRecoverOnceDuringTheSameRound() {
        enable();
        Room room=activeRoom();
        room.setPhase("active");
        room.setTurnStartedAt(java.time.Instant.now());
        room.setTurnDurationSeconds(60.0);
        when(rooms.getByPhase("turnIntro",100)).thenReturn(List.of());
        when(rooms.getByPhase("active",100)).thenReturn(List.of(room));
        for(String uid:List.of(HUMAN,BOT)){
            when(rooms.getPlayer(ROOM_ID,uid)).thenReturn(Optional.of(
                RoomPlayer.builder().uid(uid).roomId(ROOM_ID).teamId(TEAM)
                    .isTestBot(uid.equals(BOT)).build()));
        }
        when(usage.activeSessions()).thenReturn(List.of());
        String key=TEAM+":first";
        when(usage.reserve(ROOM_ID,1,TEAM,BOT,key)).thenReturn(
            AiVoiceSession.builder().sessionId("failed").status("failed")
                .errorCode("GAME_VOICE_SESSION_CLOSED").build());
        when(usage.reserve(ROOM_ID,1,TEAM,BOT,key+":recovery1")).thenReturn(
            AiVoiceSession.builder().sessionId("retry").status("pending").build());
        when(livekit.createAiDispatch(eq(ROOM_ID),anyString())).thenReturn(Map.of("id","recovered"));
        scheduler.reconcile();
        verify(usage).markDispatched("retry","recovered");
        verify(livekit,times(1)).createAiDispatch(eq(ROOM_ID),anyString());
    }

    @Test
    void dispatchesVoiceForAiWithOneSilentScriptedTeammateInTestRoom() {
        enable();
        String scripted="testbot-abcdef-3";
        Room room=activeRoom();
        room.setIsTestRoom(true);
        room.setTestBotIds(new java.util.ArrayList<>(List.of(scripted)));
        room.setTeamRosters(Map.of(TEAM,List.of(scripted,BOT)));
        when(rooms.getByPhase("turnIntro",100)).thenReturn(List.of(room));
        when(rooms.getByPhase("active",100)).thenReturn(List.of());
        when(rooms.getPlayer(ROOM_ID,scripted)).thenReturn(Optional.of(
                RoomPlayer.builder().uid(scripted).roomId(ROOM_ID)
                    .teamId(TEAM).isTestBot(true).build()));
        when(rooms.getPlayer(ROOM_ID,BOT)).thenReturn(Optional.of(
                RoomPlayer.builder().uid(BOT).roomId(ROOM_ID)
                    .teamId(TEAM).isTestBot(true).build()));
        when(usage.activeSessions()).thenReturn(List.of());
        when(usage.reserve(eq(ROOM_ID),eq(1),eq(TEAM),eq(BOT),anyString()))
                .thenReturn(AiVoiceSession.builder().sessionId("ai_scripted_session")
                    .status("pending").build());
        when(livekit.createAiDispatch(eq(ROOM_ID),anyString()))
                .thenReturn(Map.of("id","dispatch-scripted"));

        scheduler.reconcile();
        verify(livekit).createAiDispatch(eq(ROOM_ID),argThat(metadata->
                metadata.contains(BOT) && metadata.contains("ai_scripted_session")));
    }

    @Test
    void willNotDispatchScriptedBotPartnerInNonTestRoom(){
        enable();
        String scripted="testbot-abcdef-3";
        Room room=activeRoom();
        room.setTeamRosters(Map.of(TEAM,List.of(scripted,BOT)));
        when(rooms.getByPhase("turnIntro",100)).thenReturn(List.of(room));
        when(rooms.getByPhase("active",100)).thenReturn(List.of());
        when(rooms.getPlayer(ROOM_ID,scripted)).thenReturn(Optional.of(
                RoomPlayer.builder().uid(scripted).roomId(ROOM_ID)
                    .teamId(TEAM).isTestBot(true).build()));
        scheduler.reconcile();
        verify(livekit,never()).createAiDispatch(anyString(),anyString());
    }

    @Test
    void deadlockedOwnerAiDuetRestartsOnceOnSameTurnWithBudgetGuardStillApplied() {
        enable();
        String second="ai-gpt-live-bbbbbbbbbbbbbbbbbb";
        Room room=activeRoom();
        room.setPhase("active");
        room.setTurnStartedAt(java.time.Instant.now());
        room.setTurnDurationSeconds(60.0);
        room.setTeamRosters(Map.of(TEAM,List.of(BOT,second)));
        when(rooms.getByPhase("turnIntro",100)).thenReturn(List.of());
        when(rooms.getByPhase("active",100)).thenReturn(List.of(room));
        for(String uid:List.of(BOT,second)){
            when(rooms.getPlayer(ROOM_ID,uid)).thenReturn(Optional.of(
                RoomPlayer.builder().uid(uid).roomId(ROOM_ID).teamId(TEAM)
                    .isTestBot(true).build()));
        }
        when(usage.activeSessions()).thenReturn(List.of());
        String base=TEAM+":first:";
        when(usage.gameSessions(ROOM_ID,1)).thenReturn(List.of(
            AiVoiceSession.builder().sessionId("ai_failed_old")
                .roomId(ROOM_ID).gameNumber(1).teamId(TEAM)
                .botUid(BOT).mode("game").status("failed")
                .errorCode("DUET_DEADLOCK").turnKey(base+BOT).build()
        ));
        when(usage.reserveDuo(eq(ROOM_ID),eq(1),eq(TEAM),
                eq(List.of(BOT,second)),eq(List.of(base+BOT+":recovery1",
                        base+second+":recovery1"))))
                .thenReturn(List.of(
                    AiVoiceSession.builder().sessionId("ai_retry_"+BOT)
                            .botUid(BOT).status("pending").build(),
                    AiVoiceSession.builder().sessionId("ai_retry_"+second)
                            .botUid(second).status("pending").build()));
        when(livekit.createAiDispatch(eq(ROOM_ID),anyString()))
                .thenReturn(Map.of("id","retry-dispatch"));

        scheduler.reconcile();
        verify(livekit,times(2)).createAiDispatch(eq(ROOM_ID),anyString());
        verify(usage).markDispatched("ai_retry_"+BOT,"retry-dispatch");
        verify(usage).markDispatched("ai_retry_"+second,"retry-dispatch");
    }

    @Test
    void duetDoesNotPayForRestartWithLessThanSixteenSecondsLeft() {
        enable();
        String second="ai-gpt-live-bbbbbbbbbbbbbbbbbb";
        Room room=activeRoom();
        room.setPhase("active");
        room.setTurnStartedAt(java.time.Instant.now().minusSeconds(55));
        room.setTurnDurationSeconds(60.0);
        room.setTeamRosters(Map.of(TEAM,List.of(BOT,second)));
        when(rooms.getByPhase("turnIntro",100)).thenReturn(List.of());
        when(rooms.getByPhase("active",100)).thenReturn(List.of(room));
        for(String uid:List.of(BOT,second)){
            when(rooms.getPlayer(ROOM_ID,uid)).thenReturn(Optional.of(
                RoomPlayer.builder().uid(uid).roomId(ROOM_ID).teamId(TEAM)
                    .isTestBot(true).build()));
        }
        when(usage.activeSessions()).thenReturn(List.of());
        String base=TEAM+":first:";
        when(usage.gameSessions(ROOM_ID,1)).thenReturn(List.of(
            AiVoiceSession.builder().sessionId("ai_failed_old")
                .roomId(ROOM_ID).gameNumber(1).teamId(TEAM)
                .botUid(BOT).mode("game").status("failed")
                .errorCode("DUET_DEADLOCK").turnKey(base+BOT).build()
        ));
        when(usage.reserveDuo(eq(ROOM_ID),eq(1),eq(TEAM),
                eq(List.of(BOT,second)),anyList())).thenReturn(List.of(
                AiVoiceSession.builder().status("failed").build(),
                AiVoiceSession.builder().status("failed").build()));
        scheduler.reconcile();
        verify(livekit,never()).createAiDispatch(anyString(),anyString());
    }

    @Test
    void duetReservesBothBeforeDispatchingFirstPaidParticipant() {
        enable();
        String second="ai-gpt-live-bbbbbbbbbbbbbbbbbb";
        Room room=activeRoom();
        room.setTeamRosters(Map.of(TEAM,List.of(BOT,second)));
        when(rooms.getByPhase("turnIntro",100)).thenReturn(List.of(room));
        when(rooms.getByPhase("active",100)).thenReturn(List.of());
        for(String uid:List.of(BOT,second)){
            when(rooms.getPlayer(ROOM_ID,uid)).thenReturn(Optional.of(
                    RoomPlayer.builder().roomId(ROOM_ID).uid(uid)
                            .teamId(TEAM).isTestBot(true).build()));
        }
        when(usage.activeSessions()).thenReturn(List.of());
        when(usage.gameSessions(ROOM_ID,1)).thenReturn(List.of());
        when(usage.reserveDuo(eq(ROOM_ID),eq(1),eq(TEAM),
                eq(List.of(BOT,second)),anyList())).thenReturn(List.of(
                AiVoiceSession.builder().sessionId("ai_pair_1")
                        .botUid(BOT).status("pending").build(),
                AiVoiceSession.builder().sessionId("ai_pair_2")
                        .botUid(second).status("pending").build()));
        when(livekit.createAiDispatch(eq(ROOM_ID),anyString())).thenReturn(
                Map.of("id","dispatch-one"),Map.of("id","dispatch-two"));

        scheduler.reconcile();

        org.mockito.InOrder order=inOrder(usage,livekit);
        order.verify(usage).reserveDuo(eq(ROOM_ID),eq(1),eq(TEAM),
                eq(List.of(BOT,second)),anyList());
        order.verify(livekit).createAiDispatch(eq(ROOM_ID),anyString());
        verify(livekit,times(2)).createAiDispatch(eq(ROOM_ID),anyString());
        verify(usage).markDispatched("ai_pair_1","dispatch-one");
        verify(usage).markDispatched("ai_pair_2","dispatch-two");
    }

    @Test
    void failedSecondDuetDispatchStopsOrphanedFirstImmediately() {
        enable();
        String second="ai-gpt-live-bbbbbbbbbbbbbbbbbb";
        Room room=activeRoom();
        room.setTeamRosters(Map.of(TEAM,List.of(BOT,second)));
        when(rooms.getByPhase("turnIntro",100)).thenReturn(List.of(room));
        when(rooms.getByPhase("active",100)).thenReturn(List.of());
        for(String uid:List.of(BOT,second))
            when(rooms.getPlayer(ROOM_ID,uid)).thenReturn(Optional.of(
                    RoomPlayer.builder().roomId(ROOM_ID).uid(uid)
                            .teamId(TEAM).isTestBot(true).build()));
        when(usage.activeSessions()).thenReturn(List.of());
        when(usage.gameSessions(ROOM_ID,1)).thenReturn(List.of());
        when(usage.reserveDuo(eq(ROOM_ID),eq(1),eq(TEAM),
                eq(List.of(BOT,second)),anyList())).thenReturn(List.of(
                AiVoiceSession.builder().sessionId("ai_pair_1")
                        .botUid(BOT).status("pending").build(),
                AiVoiceSession.builder().sessionId("ai_pair_2")
                        .botUid(second).status("pending").build()));
        when(livekit.createAiDispatch(eq(ROOM_ID),anyString())).thenReturn(
                Map.of("id","dispatch-one"))
                .thenThrow(new RuntimeException("dispatch failed"));

        scheduler.reconcile();

        verify(usage).failDispatch("ai_pair_2","DUET_DISPATCH_FAILED");
        verify(livekit).deleteAiDispatch(ROOM_ID,"dispatch-one");
        verify(usage).beginStopping("ai_pair_1");
    }

    @Test
    void offTurnSmallTalkEndsAtBeginningOfAnotherTeamsTurnIntro() {
        enable();
        Room room=activeRoom();
        AiVoiceSession oldChat=AiVoiceSession.builder()
                .sessionId("ai_old_off_turn_chat")
                .status("running").mode("smalltalk")
                .roomId(ROOM_ID).gameNumber(1)
                .teamId("other-team")
                .botUid("ai-gpt-live-bbbbbbbbbbbbbbbbbb")
                .speakerUid(HUMAN)
                .livekitDispatchId("smalltalk-dispatch").build();
        when(usage.activeSessions()).thenReturn(List.of(oldChat));
        when(rooms.getById(ROOM_ID)).thenReturn(Optional.of(room));
        when(rooms.getByPhase("turnIntro",100)).thenReturn(List.of());
        when(rooms.getByPhase("active",100)).thenReturn(List.of());

        scheduler.reconcile();

        verify(livekit).deleteAiDispatch(ROOM_ID,"smalltalk-dispatch");
        verify(usage).beginStopping("ai_old_off_turn_chat");
    }

    @Test
    void neverDispatchesAnAiFromAnotherActualTeamEvenIfFrozenRosterSaysActive() {
        enable();
        when(rooms.getByPhase("turnIntro",100)).thenReturn(List.of(activeRoom()));
        when(rooms.getByPhase("active",100)).thenReturn(List.of());
        when(rooms.getPlayer(ROOM_ID,HUMAN)).thenReturn(Optional.of(
            RoomPlayer.builder().uid(HUMAN).roomId(ROOM_ID).teamId(TEAM).build()));
        when(rooms.getPlayer(ROOM_ID,BOT)).thenReturn(Optional.of(
            RoomPlayer.builder().uid(BOT).roomId(ROOM_ID).teamId("other-team").build()));
        scheduler.reconcile();
        verify(livekit,never()).createAiDispatch(anyString(),anyString());
        verify(usage,never()).reserve(anyString(),anyInt(),anyString(),anyString(),anyString());
    }

    @Test
    void neverDispatchesFalseAiDuoWhenActualBotSeatsAreInSeparateTeams() {
        enable();
        String second="ai-gpt-live-bbbbbbbbbbbbbbbbbb";
        Room room=activeRoom();
        room.setTeamRosters(Map.of(TEAM,List.of(BOT,second)));
        when(rooms.getByPhase("turnIntro",100)).thenReturn(List.of(room));
        when(rooms.getByPhase("active",100)).thenReturn(List.of());
        when(rooms.getPlayer(ROOM_ID,BOT)).thenReturn(Optional.of(
            RoomPlayer.builder().uid(BOT).roomId(ROOM_ID).teamId(TEAM).build()));
        when(rooms.getPlayer(ROOM_ID,second)).thenReturn(Optional.of(
            RoomPlayer.builder().uid(second).roomId(ROOM_ID).teamId("other-team").build()));
        scheduler.reconcile();
        verify(livekit,never()).createAiDispatch(anyString(),anyString());
        verify(usage,never()).reserve(anyString(),anyInt(),anyString(),anyString(),
                anyString(),isNull(),eq(true));
    }

    @Test
    void neverStartsPaidInferenceWhenDispatchNotEnabled() {
        ReflectionTestUtils.setField(scheduler,"featureEnabled",true);
        ReflectionTestUtils.setField(scheduler,"dispatchEnabled",false);
        ReflectionTestUtils.setField(scheduler,"workerSecret",
                "this_is_a_sufficiently_long_private_worker_key");
        scheduler.reconcile();
        verifyNoInteractions(rooms,usage,livekit);
    }

    @Test
    void oneActiveSessionBlocksSecondPaidDispatch() {
        enable();
        when(rooms.getByPhase("turnIntro",100)).thenReturn(List.of(activeRoom()));
        when(rooms.getByPhase("active",100)).thenReturn(List.of());
        when(rooms.getPlayer(ROOM_ID,HUMAN)).thenReturn(Optional.of(
                RoomPlayer.builder().uid(HUMAN).roomId(ROOM_ID)
                    .teamId(TEAM).isTestBot(false).build()));
        when(rooms.getPlayer(ROOM_ID,BOT)).thenReturn(Optional.of(
                RoomPlayer.builder().uid(BOT).roomId(ROOM_ID)
                    .teamId(TEAM).isTestBot(true).build()));
        when(usage.activeSessions()).thenReturn(List.of(
                AiVoiceSession.builder().sessionId("ai_existing").status("running").build()));
        scheduler.reconcile();
        verify(livekit,never()).createAiDispatch(anyString(),anyString());
    }

    @Test void shortReconnectKeepsExistingAgentButNeverDispatchesWhilePaused(){
        enable();
        Room room=activeRoom();
        room.setGamePaused(true);
        when(rooms.getById(ROOM_ID)).thenReturn(Optional.of(room));
        when(rooms.getByPhase("turnIntro",100)).thenReturn(List.of(room));
        for(String uid:List.of(BOT,HUMAN))when(rooms.getPlayer(ROOM_ID,uid))
            .thenReturn(Optional.of(RoomPlayer.builder().uid(uid).teamId(TEAM).isTestBot(uid.equals(BOT)).build()));
        var worker=AiVoiceSession.builder().sessionId("active").roomId(ROOM_ID).gameNumber(1)
            .teamId(TEAM).mode("game").turnKey(TEAM+":first").botUid(BOT).status("running").build();
        when(usage.activeSessions()).thenReturn(List.of(worker));
        scheduler.reconcile();
        room.setGamePaused(false);
        scheduler.reconcile();
        verify(usage,never()).beginStopping(anyString());
        verifyNoInteractions(livekit);
        room.setPhase("appeal");
        when(rooms.getByPhase("turnIntro",100)).thenReturn(List.of());
        scheduler.reconcile();
        verify(usage).beginStopping("active");
    }

    @Test void removedDispatchReleasesChannelEvenWithoutFirstUsageReport(){
        enable();
        var session=AiVoiceSession.builder().sessionId("early").roomId(ROOM_ID).gameNumber(1)
            .teamId(TEAM).botUid(BOT).status("running").livekitDispatchId("lk-1").build();
        when(usage.activeSessions()).thenReturn(List.of(session));
        scheduler.reconcile();
        var order=inOrder(usage,livekit);
        order.verify(usage).beginStopping("early");
        order.verify(livekit).deleteAiDispatch(ROOM_ID,"lk-1");
        order.verify(usage).dispatchRemoved("early");
    }

    @Test void unknownRemovalMustNotAllowTwoPaidAgents(){
        enable();
        var session=AiVoiceSession.builder().sessionId("late").roomId(ROOM_ID).gameNumber(1)
            .teamId(TEAM).botUid(BOT).status("running").livekitDispatchId("lk-2").build();
        when(usage.activeSessions()).thenReturn(List.of(session));
        doThrow(new RuntimeException("offline")).when(livekit).deleteAiDispatch(ROOM_ID,"lk-2");
        scheduler.reconcile();
        verify(usage).beginStopping("late");
        verify(usage,never()).dispatchRemoved(anyString());
    }

    @Test void settlingReservesBudgetAndAcceptsLateFinalUsage(){
        var repo=mock(AiVoiceSessionRepository.class);
        var service=new AiVoiceUsageService(repo);
        for(String field:List.of("inputRate","outputRate","monthlyBudget"))
            ReflectionTestUtils.setField(service,field,java.math.BigDecimal.ONE);
        var s=AiVoiceSession.builder().sessionId("s").roomId(ROOM_ID).status("running").build();
        when(repo.findOneBySessionId("s")).thenReturn(Optional.of(s));
        when(repo.findByCreatedAtGreaterThanEqualOrderByCreatedAtDesc(any())).thenReturn(List.of(s));
        service.beginStopping("s");
        service.dispatchRemoved("s");
        org.junit.jupiter.api.Assertions.assertEquals("settling",s.getStatus());
        org.junit.jupiter.api.Assertions.assertEquals(new java.math.BigDecimal("0.20"),service.budget().get("reservedUsd"));
        service.report("s",7,123,9,true,null);
        service.dispatchRemoved("s");
        org.junit.jupiter.api.Assertions.assertEquals("finished",s.getStatus());
        org.junit.jupiter.api.Assertions.assertEquals(7,s.getVoiceSeconds().intValue());
    }
}
