package ru.hothat.game.usecase;

import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import ru.hothat.game.domain.*;
import ru.hothat.game.port.RoomLifecyclePort;
import ru.hothat.game.store.MatchSession;
import ru.hothat.game.store.MatchStore;
import ru.hothat.support.*;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static ru.hothat.support.Matches.*;
import static ru.hothat.game.usecase.MatchPresenceReconciler.Outcome.*;

class MatchReturnTest {
    private final TestClock clock = TestClock.start();
    private final MatchEngine engine = new MatchEngine(clock, new PredictableRandom());
    private final MatchSession session = mock(MatchSession.class);
    private final MatchPresenceReconciler presence = new MatchPresenceReconciler(
            engine, mock(RoomLifecyclePort.class), clock, mock(ApplicationEventPublisher.class));
    private final Set<String> all = Set.of(ANN, BOB, CAT, DAN);
    private final Set<String> noAnn = Set.of(BOB, CAT, DAN);

    private MatchState match(boolean ranked) {
        var m = new MatchState("hat-0123456789abcdef", true, false, ranked, Set.of(), 60);
        Matches.start(engine, m, List.of("небо","море","лес"));
        m.awaitPresentation();
        all.forEach(uid -> assertTrue(m.confirmScreen(uid, clock.millis(), 0L)));
        clock.advance(1600);
        when(session.state()).thenReturn(m);
        engine.beginTurn(m, ANN);
        return m;
    }

    @Test void reconnectRequiresOwnPaintAndDoesNotRestartEitherClock() {
        var m = match(false);
        long epoch = m.getSceneEpochMs();
        clock.advance(20300);
        assertEquals(PAUSED, presence.reconcile(session, noAnn, false).outcome());
        long pause = m.getPauseStartedAtMs();
        clock.advance(12300);
        assertFalse(m.confirmScreen(BOB, clock.millis(), pause));
        assertFalse(m.confirmScreen(ANN, clock.millis(), pause - 1));
        assertEquals(PAUSED, presence.reconcile(session, all, false).outcome());
        assertTrue(m.confirmScreen(ANN, clock.millis(), pause));
        assertEquals(RESUMED, presence.reconcile(session, all, false).outcome());
        assertEquals(clock.millis()+39700, TurnRules.deadline(m));
        assertEquals(epoch, m.getSceneEpochMs());
        assertEquals(RUNNING, presence.reconcile(session, all, false).outcome());
        assertTrue(m.getDisconnectedSince().isEmpty());
        assertFalse(m.confirmScreen(ANN, clock.millis(), pause));
    }

    @Test void longHostPauseDoesNotSpendTheReconnectBudget() {
        var m = match(false);
        clock.advance(5000);
        engine.pauseByHost(m);
        long pause = m.getPauseStartedAtMs();
        clock.advance(300000);
        assertEquals(PAUSED, presence.reconcile(session, noAnn, false).outcome());
        engine.pauseByHost(m);
        assertEquals(List.of(ANN), m.getPauseMissingUids());
        clock.advance(89999);
        assertEquals(PAUSED, presence.reconcile(session, noAnn, false).outcome());
        assertTrue(m.confirmScreen(ANN, clock.millis(), pause));
        assertEquals(PAUSED, presence.reconcile(session, all, false).outcome());
        assertTrue(m.isHostPaused());
        assertEquals(55000, m.getPausedTurnRemainingMs());
        assertTrue(m.getPauseMissingUids().isEmpty());
        assertTrue(m.getDisconnectedSince().isEmpty());
        engine.resume(m);
        assertEquals(clock.millis()+55000, TurnRules.deadline(m));
    }

    @Test void releaseHostPauseWhileTwoAreAwayAndOneDropsAgain() {
        var m = match(false);
        engine.pauseByHost(m);
        presence.reconcile(session, Set.of(CAT,DAN), false);
        var store = mock(MatchStore.class);
        when(store.open(m.getRoomId())).thenReturn(session);
        new ResumeMatchUseCase(store, engine, mock(MatchViewAssembler.class)).run(null,m.getRoomId());
        assertFalse(m.isHostPaused());
        assertTrue(m.isPaused());
        long pause = m.getPauseStartedAtMs();
        assertTrue(m.confirmScreen(ANN, clock.millis(), pause));
        assertEquals(List.of(BOB), presence.reconcile(session, Set.of(ANN,CAT,DAN), false).missing());
        presence.reconcile(session, Set.of(CAT,DAN), false);
        assertTrue(m.confirmScreen(BOB, clock.millis(), pause));
        assertEquals(List.of(ANN), presence.reconcile(session, all, false).missing());
        assertTrue(m.confirmScreen(ANN, clock.millis(), pause));
        assertEquals(RESUMED, presence.reconcile(session, all, false).outcome());
    }

    @Test void laterDisconnectHasItsOwnTimeoutInBothModes() {
        for (boolean ranked : List.of(false,true)) {
            var m = match(ranked);
            long limit = ranked ? 180000 : 90000;
            presence.reconcile(session, noAnn, false);
            clock.advance(limit-1);
            assertEquals(PAUSED, presence.reconcile(session, Set.of(CAT,DAN), false).outcome());
            clock.advance(1);
            var result = presence.reconcile(session, Set.of(CAT,DAN), false);
            assertEquals(TECHNICALLY_FINISHED, result.outcome());
            assertEquals(List.of(ANN),result.missing());
            assertEquals(MatchPhase.FINISHED,m.getPhase());
        }
    }

    @Test void votingKeepsExactlySixSecondsAfterReconnect() {
        var m = match(false);
        engine.complete(m, m.getTurnId());
        clock.advance(4000);
        presence.reconcile(session, noAnn, false);
        clock.advance(42000);
        assertEquals(6000,m.getPausedAppealRemainingMs());
        assertTrue(m.confirmScreen(ANN, clock.millis(), m.getPauseStartedAtMs()));
        assertEquals(RESUMED,presence.reconcile(session, all, false).outcome());
        assertEquals(clock.millis()+6000,m.getAppealEndsAt());
    }

    @Test void olderClientsDoNotGetStuckWaitingForANewProtocol() {
        var m = Matches.started(engine,"небо","море","лес");
        when(session.state()).thenReturn(m);
        assertEquals(PAUSED,presence.reconcile(session,noAnn,false).outcome());
        assertEquals(RESUMED,presence.reconcile(session,all,false).outcome());
    }
}
