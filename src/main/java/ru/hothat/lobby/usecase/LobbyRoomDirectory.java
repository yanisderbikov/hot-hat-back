package ru.hothat.lobby.usecase;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import ru.hothat.lobby.domain.LobbyVisibility;
import ru.hothat.model.room.RoomPlayer;
import ru.hothat.repository.GetterRoom;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Сколько живых игроков в каждой комнате витрины — одним запросом на весь
 * список сразу.
 *
 * <p>Появился ради того же веера, что справочники дружбы и переписки. Браузер
 * сегодня узнаёт состав комнаты подпиской на её игроков, то есть заводит
 * отдельную подписку на каждую комнату, которую хочет показать; сервер,
 * повторив это в лоб, читал бы состав комнаты в цикле по списку. Здесь строки
 * игроков всех названных комнат забираются пачкой ({@code getPlayersOfRooms} —
 * «room_id in (…)»), а дальше счёт идёт по карте в памяти.
 *
 * <p>Спрашивают у него только те комнаты, чей собственный счётчик протух:
 * свежий счётчик комната ведёт сама, и за него платить чтением незачем.
 * В обычный час это означает ноль запросов на всю витрину.
 */
@Component
@RequiredArgsConstructor
public class LobbyRoomDirectory {

    private final GetterRoom getterRoom;
    private final org.springframework.jdbc.core.JdbcTemplate db;

    public record Broadcast(String roster, String score, String date, int viewers, String hostName, String hostAvatar) {}

    /** Only rooms already visible to this viewer. Spectators and private IDs stay out. */
    public Map<String,Broadcast> broadcasts(List<String> ids) {
        if (ids.isEmpty()) return Map.of();
        String params = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        Map<String,Broadcast> result = new HashMap<>();
        String sql = """
            WITH teams AS (
                SELECT t.room_id, t.team_order, t.team_id, t.score,
                       string_agg(p.name, ' + ' ORDER BY p.joined_at,p.uid) AS players
                  FROM room_team t JOIN room_player p ON p.room_id=t.room_id AND p.team_id=t.team_id
                 WHERE p.banned_at IS NULL AND t.room_id IN (%s)
                 GROUP BY t.room_id,t.team_order,t.team_id,t.score
            )
            SELECT r.id, string_agg(t.players,' · ' ORDER BY t.team_order,t.team_id) AS roster,
                   string_agg(t.score::text,':' ORDER BY t.team_order,t.team_id) AS scoreline,
                   COALESCE(g.created_at,r.created_at) AS broadcast_at,
                   (SELECT count(*) FROM room_spectator s
                     WHERE s.room_id=r.id AND s.last_seen_at >= CASE WHEN s.preview THEN ?::bigint ELSE ?::bigint END
                       AND NOT EXISTS (SELECT FROM room_player p WHERE p.room_id=s.room_id
                           AND p.uid=s.uid AND NULLIF(p.team_id,'') IS NOT NULL AND p.banned_at IS NULL)) AS viewer_count,
                   COALESCE(NULLIF(host.name,''),profile.nickname) AS host_name, encode(avatar.sha256,'hex') AS host_avatar
              FROM teams t JOIN room r ON r.id=t.room_id
              LEFT JOIN hh_highlight_game g ON g.room_id=r.id AND g.game_number=r.game_number
              LEFT JOIN room_player host ON host.room_id=r.id AND host.uid=r.created_by
              LEFT JOIN v2.legacy_id_bridge bridge ON bridge.kind='player' AND bridge.legacy_id=r.created_by
              LEFT JOIN v2.player_profile profile ON profile.player_id=bridge.v2_id
              LEFT JOIN v2.player_avatar avatar ON avatar.player_id=bridge.v2_id
             GROUP BY r.id,r.created_at,g.created_at,host.name,profile.nickname,avatar.sha256
            """.formatted(params);
        var args = new java.util.ArrayList<Object>(ids);
        long now = System.currentTimeMillis();
        args.add(now - 2 * LobbyReadLimits.PREVIEW_HEARTBEAT_MS);
        args.add(now - ru.hothat.room.domain.RoomPresence.SPECTATOR_WINDOW_MS);
        db.query(sql, rs -> {
            var date = rs.getTimestamp(4);
            result.put(rs.getString(1),new Broadcast(rs.getString(2),rs.getString(3),
                    date == null ? null : date.toInstant().toString(),
                    rs.getInt(5), rs.getString(6), rs.getString(7)));
        }, args.toArray());
        return result;
    }

    /** Считает живых игроков; пустой список комнат в базу не идёт. */
    public Snapshot countAlivePlayers(Collection<String> roomIds, long nowMs) {
        List<String> wanted = roomIds.stream()
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .toList();
        Map<String, Integer> byRoom = new HashMap<>();
        for (RoomPlayer player : getterRoom.getPlayersOfRooms(wanted)) {
            boolean alive = LobbyVisibility.playerAlive(
                    Boolean.TRUE.equals(player.getIsTestBot()),
                    player.getLastSeenAt() == null ? 0L : player.getLastSeenAt(),
                    nowMs);
            if (alive) {
                byRoom.merge(player.getRoomId(), 1, Integer::sum);
            }
        }
        return new Snapshot(byRoom);
    }

    /** Посчитанные комнаты. Запросов больше не делает — только карта в памяти. */
    public static final class Snapshot {

        private final Map<String, Integer> byRoom;

        private Snapshot(Map<String, Integer> byRoom) {
            this.byRoom = byRoom;
        }

        /** Сколько живых игроков в комнате; о комнате не спрашивали — ноль. */
        public int alive(String roomId) {
            return byRoom.getOrDefault(roomId, 0);
        }
    }
}
