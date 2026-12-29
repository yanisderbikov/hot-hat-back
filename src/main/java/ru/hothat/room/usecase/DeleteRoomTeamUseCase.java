package ru.hothat.room.usecase;

import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;
import ru.hothat.model.room.Room;
import ru.hothat.model.room.RoomPlayer;
import ru.hothat.model.room.RoomTeam;
import ru.hothat.repository.GetterRoom;
import ru.hothat.repository.SaverRoom;
import ru.hothat.testbot.usecase.ReleaseTestBotSeatUseCase;
import ru.hothat.util.Json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Распустить пару до старта, сохранив участие людей в комнате. */
@Service
@RequiredArgsConstructor
public class DeleteRoomTeamUseCase {

    private final RoomAccessGuard roomAuthz;
    private final GetterRoom getterRoom;
    private final SaverRoom saverRoom;

    @PreAuthorize("hasRole('USER')")
    @Transactional
    public void run(HotHatUser user, String roomId, String teamId) {
        Room room = roomAuthz.requireHostRoomForWrite(user, roomId);
        roomAuthz.requireMember(user, roomId);
        if (!"setup".equals(room.getPhase()) || Boolean.TRUE.equals(room.getRanked())) {
            throw ApiException.of("ROOM_SETUP_ONLY", 409);
        }
        getterRoom.getTeam(roomId, teamId)
                .orElseThrow(() -> ApiException.of("ROOM_TEAM_NOT_FOUND", 404));

        var ids = new ArrayList<>(room.getTestBotIds() == null ? List.<String>of() : room.getTestBotIds());
        Map<String,Object> runtime = new LinkedHashMap<>(
                room.getTestBotRuntime() == null ? Map.of() : room.getTestBotRuntime());
        for (RoomPlayer player : getterRoom.getPlayers(roomId)) {
            if (!teamId.equals(player.getTeamId())) continue;
            if (Boolean.TRUE.equals(player.getIsTestBot())) {
                ids.remove(player.getUid());
                runtime.remove(player.getUid());
                saverRoom.deletePlayer(roomId, player.getUid());
            } else {
                player.setTeamId(null);
                saverRoom.savePlayer(player);
            }
        }
        String reserved = ReleaseTestBotSeatUseCase.RESERVED_SLOTS;
        var released = new LinkedHashMap<>(Json.map(runtime.get(reserved)));
        released.values().removeIf(seat -> teamId.equals(Json.map(seat).get("teamId")));
        if (released.isEmpty()) runtime.remove(reserved);
        else runtime.put(reserved, released);
        room.setTestBotRuntime(runtime);
        room.setTestBotIds(ids);
        saverRoom.deleteTeam(roomId, teamId);

        List<String> order = new ArrayList<>(
                room.getTeamOrder() == null ? List.<String>of() : room.getTeamOrder());
        order.remove(teamId);
        for (RoomTeam remaining : getterRoom.getTeams(roomId)) {
            int index = order.indexOf(remaining.getTeamId());
            if (index >= 0 && !Integer.valueOf(index).equals(remaining.getOrder())) {
                remaining.setOrder(index);
                saverRoom.saveTeam(remaining);
            }
        }
        if (teamId.equals(room.getCurrentTeamId())) room.setCurrentTeamId(null);
        room.setLastActivityAt(System.currentTimeMillis());
        room.setTeamOrder(order);
        saverRoom.save(room);
    }
}
