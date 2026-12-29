package ru.hothat.room.usecase;

import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;
import ru.hothat.model.room.Room;
import ru.hothat.model.room.RoomTeam;
import ru.hothat.repository.GetterRoom;
import ru.hothat.repository.SaverRoom;
import ru.hothat.room.domain.RoomPhase;
import ru.hothat.room.domain.RoomSeatingPolicy;

/** Переименование сохраняет места, приглашения и очередь хода. */
@Service
@RequiredArgsConstructor
public class RenameRoomTeamUseCase {

    private final RoomAccessGuard roomAuthz;
    private final GetterRoom getterRoom;
    private final SaverRoom saverRoom;

    @PreAuthorize("hasRole('USER')")
    @Transactional
    public void run(HotHatUser user, String roomId, String teamId, String input) {
        Room room = roomAuthz.requireHostRoomForWrite(user, roomId);
        roomAuthz.requireMember(user, roomId);
        if (!"setup".equals(room.getPhase()) || Boolean.TRUE.equals(room.getRanked())) {
            throw ApiException.of("ROOM_SETUP_ONLY", 409);
        }
        RoomTeam team = getterRoom.getTeam(roomId, teamId)
                .orElseThrow(() -> ApiException.of("ROOM_TEAM_NOT_FOUND", 404));
        String name = input.replaceAll("\\s+", " ").strip();
        if (name.isBlank() || name.length() > 50) throw ApiException.of("INVALID_TEAM_NAME", 400);
        var others = getterRoom.getTeams(roomId).stream()
                .filter(row -> !teamId.equals(row.getTeamId())).map(RoomTeam::getName).toList();
        RoomSeatingPolicy.refuseTeamCreation(RoomPhase.fromWire(room.getPhase()), others.size(), name, others)
                .ifPresent(refusal -> { throw RoomRefusals.of(refusal); });
        team.setName(name);
        saverRoom.saveTeam(team);
        room.setLastActivityAt(System.currentTimeMillis());
        saverRoom.save(room);
    }
}
