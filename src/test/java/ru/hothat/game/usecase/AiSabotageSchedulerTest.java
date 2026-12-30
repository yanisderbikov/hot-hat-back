package ru.hothat.game.usecase;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import ru.hothat.model.room.Room;
import ru.hothat.repository.GetterRoom;
import static org.mockito.Mockito.*;

class AiSabotageSchedulerTest {
    @Test void noLegacyDeadlineRequiredAndNoBurstOnAdjacentTicks(){
        GetterRoom rooms=mock(GetterRoom.class);
        UseWeaponUseCase shots=mock(UseWeaponUseCase.class);
        AiSabotageScheduler scheduler=new AiSabotageScheduler(rooms,shots);
        String bot="ai-gpt-live-bbbbbbbbbbbbbbbbbb";
        Room room=Room.builder().id("hat-1234567890abcdef").phase("active").gameMode("sabotage")
                .turnId("turn").turnStartedAt(Instant.now().minusSeconds(21)).turnDurationSeconds(60d)
                .teamRosters(Map.of("one",List.of("user","guest"),"two",List.of(bot,"human")))
                .currentTeamId("one").build();
        when(rooms.getByPhase("active",100)).thenReturn(List.of(room));
        when(shots.tryBotShot(eq(room.getId()),eq("turn"),eq(bot),any(),eq(0))).thenReturn(true);
        scheduler.tick();
        scheduler.tick();
        verify(shots).tryBotShot(eq(room.getId()),eq("turn"),eq(bot),any(),eq(0));
        room.setTurnId("expired");
        room.setTurnStartedAt(Instant.now().minusSeconds(63));
        scheduler.tick();
        room.setTurnStartedAt(Instant.now().minusSeconds(24));
        room.setCurrentTeamId("two");
        scheduler.tick();
        verifyNoMoreInteractions(shots);
    }

    @Test void onlySharedLiveMenu(){
        for(var w:ru.hothat.game.domain.WeaponRegistry.all()){
            org.junit.jupiter.api.Assertions.assertEquals(!w.ownerOnly() &&
                !List.of("negative","replacement").contains(w.type().code()),AiSabotageScheduler.playable(w.type()));
        }
    }
}
