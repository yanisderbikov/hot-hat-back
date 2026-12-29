package ru.hothat.room.usecase;

import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.hothat.config.HotHatUser;
import ru.hothat.model.room.Room;
import ru.hothat.model.room.RoomPlayer;
import ru.hothat.model.room.RoomTeam;
import ru.hothat.repository.GetterRoom;
import ru.hothat.repository.SaverRoom;
import ru.hothat.room.api.dto.RoomTeamDrawResponseDTO;
import ru.hothat.room.domain.RoomPhase;
import ru.hothat.room.domain.RoomSeatingPolicy;
import ru.hothat.util.Shuffle;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Перемешать составы.
 *
 * <p>Кнопка намеренно не хозяйская ({@code app-core.js:11843}): в комнате
 * незнакомых людей право пересадить всех не должно принадлежать одному.
 *
 * <p>Каждый вызов — полностью новая жеребьёвка, включая уже рассаженных.
 * Половинчатая, которая трогала бы только свободных, выглядела бы как поломка
 * кнопки: нажал «перемешать», а сидишь там же.
 *
 * <p>Команда снимается и с тех, кто в жеребьёвке не участвовал, — с уснувших.
 * Старая серверная жеребьёвка оставляла им прежний {@code teamId}, хотя состав
 * команды переписывала целиком: вернувшийся оказывался в команде, которая его
 * не числит. Здесь состав и строки игроков говорят одно и то же.
 *
 * <p>Случайность живёт здесь, а не в правиле. Домен получает два уже
 * перемешанных списка и раскладывает их детерминированно — тогда рассадку
 * можно проверить, задав перестановку, и не гадать, что выпало генератору.
 * Зрительские места рассаженных снимаются: одно и то же лицо не может быть
 * одновременно за столом и в зале.
 */
@Service
@RequiredArgsConstructor
public class DrawRoomTeamsUseCase {

    private final RoomAccessGuard roomAuthz;
    private final GetterRoom getterRoom;
    private final SaverRoom saverRoom;
    private final RoomSeats roomSeats;
    private final RoomProjections projections;

    @PreAuthorize("hasRole('USER')")
    @Transactional
    public RoomTeamDrawResponseDTO run(HotHatUser user, String roomId) {
        Room room = roomAuthz.requireRoomForWrite(roomId);
        roomAuthz.requireMember(user, roomId);

        long now = System.currentTimeMillis();
        List<RoomTeam> teams = getterRoom.getTeams(roomId);
        List<RoomPlayer> alive = roomSeats.alivePlayers(roomId, now);
        RoomSeatingPolicy.refuseDraw(RoomPhase.fromWire(room.getPhase()), teams.size(), alive.size())
                .ifPresent(refusal -> {
                    throw RoomRefusals.of(refusal);
                });

        List<String> teamIds = teams.stream().map(RoomTeam::getTeamId).toList();
        var reservations = Boolean.TRUE.equals(room.getIsTestRoom())
                ? ru.hothat.util.Json.map(ru.hothat.util.Json.map(room.getTestBotRuntime())
                        .get(ru.hothat.testbot.usecase.ReleaseTestBotSeatUseCase.RESERVED_SLOTS)).keySet()
                : java.util.Set.<String>of();
        List<String> candidates = Shuffle.of(alive.stream().map(RoomPlayer::getUid).toList());
        var draw = drawPairs(candidates, Shuffle.of(teams), reservations, Boolean.TRUE.equals(room.getRanked()));

        if (!user.owner() && reservations.isEmpty()) {
            // Split excess AI duos across human pairs, preserving the random order otherwise.
            boolean duo = false;
            for (var pair : draw.membersByTeam().values()) {
                if (pair.size()!=2 || !pair.stream().allMatch(ru.hothat.ai.AiVoiceSeatPolicy::isAi)) continue;
                if (!duo) { duo=true; continue; }
                var others = draw.membersByTeam().values().stream()
                        .filter(p -> p.size()==2 && p.stream().noneMatch(ru.hothat.ai.AiVoiceSeatPolicy::isAi))
                        .findFirst().orElseThrow(() -> ru.hothat.config.ApiException.of("AI_DUO_LIMIT",409));
                pair.set(1,others.set(1,pair.get(1)));
            }
        }
        int seated = 0;
        for (RoomPlayer player : getterRoom.getPlayers(roomId)) {
            String teamId = teamOf(draw.membersByTeam(), player.getUid());
            player.setTeamId(teamId);
            if (teamId != null) {
                player.setLastSeenAt(now);
                saverRoom.deleteSpectator(roomId, player.getUid());
                seated++;
            }
            saverRoom.savePlayer(player);
        }
        for (RoomTeam team : teams) {
            team.setSecondSeatUid(null);
            team.setMemberUids(new ArrayList<>(
                    draw.membersByTeam().getOrDefault(team.getTeamId(), List.of())));
            saverRoom.saveTeam(team);
        }
        room.setTeamOrder(new ArrayList<>(teamIds));
        saverRoom.save(room);

        return new RoomTeamDrawResponseDTO(projections.teams(teams), seated, draw.benched().size());
    }

    /** Keep test links bound to their original slots. In casual rooms build
     * complete pairs first, leaving an odd extra player on the bench. */
    static RoomSeatingPolicy.Draw drawPairs(List<String> candidates, List<RoomTeam> teams,
                                            java.util.Set<String> reserved, boolean ranked) {
        List<String> slots = new ArrayList<>();
        for (RoomTeam team : teams) {
            int capacity = RoomSeatingPolicy.TEAM_SIZE;
            if (team.getMemberUids() != null) {
                for (String uid : team.getMemberUids()) if (reserved.contains(uid)) capacity--;
            }
            for (int i = 0; i < capacity; i++) slots.add(team.getTeamId());
        }
        if (!ranked && reserved.isEmpty() && candidates.size() >= 5 &&
                candidates.size() < slots.size() && candidates.size() % 2 != 0) {
            slots = slots.subList(0, candidates.size() - 1);
        }
        var draw = RoomSeatingPolicy.draw(candidates, slots);
        if (reserved.isEmpty()) return draw;
        for (RoomTeam team : teams) {
            if (team.getMemberUids() == null) continue;
            List<String> ids = draw.membersByTeam().computeIfAbsent(team.getTeamId(), k -> new ArrayList<>());
            int pos = 0;
            for (String uid : team.getMemberUids()) {
                if (reserved.contains(uid)) ids.add(Math.min(ids.size(), pos), uid);
                pos++;
            }
        }
        return draw;
    }

    private static String teamOf(Map<String, List<String>> membersByTeam, String uid) {
        for (Map.Entry<String, List<String>> entry : membersByTeam.entrySet()) {
            if (entry.getValue().contains(uid)) {
                return entry.getKey();
            }
        }
        return null;
    }
}
