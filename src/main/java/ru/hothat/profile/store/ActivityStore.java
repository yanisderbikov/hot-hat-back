package ru.hothat.profile.store;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import ru.hothat.common.identity.LegacyIdBridge;
import ru.hothat.util.Seasons;

import java.util.*;

@Component
@RequiredArgsConstructor
public class ActivityStore {
    private final JdbcTemplate db;
    private final LegacyIdBridge ids;

    public record Subject(String kind, String key) {}
    public record Update(String kind, String key, String revision, String before) {}

    // Match the visible first pages of games, clips, invites and league standings.
    // The response never embeds the game details, player names or signed URLs.
    private Map<Subject,String> current(String uid, UUID id) {
        var now = Seasons.now();
        var out = new LinkedHashMap<Subject,String>();
        db.query("""
            WITH mine AS (
                SELECT * FROM hh_match_seat WHERE uid=?
                ORDER BY finished_at DESC,room_id,game_number DESC LIMIT 40
            ), clips AS (
                SELECT g.id,g.status FROM hh_highlight_game g
                WHERE EXISTS (SELECT 1 FROM hh_highlight_player p WHERE p.game_id=g.id AND p.uid=? AND NOT p.bot)
                   OR EXISTS (SELECT 1 FROM hh_highlight_save s WHERE s.game_id=g.id AND s.uid=?)
                ORDER BY g.created_at DESC,g.id DESC LIMIT 30
            ), pairs AS (
                SELECT DISTINCT ON (coalesce(m.fixed_team,'partner/'||p.uid))
                    coalesce(m.fixed_team,'partner/'||p.uid) AS pair_id,m.room_id,m.game_number
                FROM mine m JOIN hh_match_seat p USING(room_id,game_number,team_id)
                WHERE m.uid<>p.uid AND NOT p.bot AND m.turns>0
                ORDER BY 1,m.finished_at DESC,m.room_id,m.game_number DESC
            ), boards AS (
                SELECT b.* FROM v2.ranking_board b
                JOIN v2.player_profile p ON p.division_language=b.division_language
                WHERE p.player_id=? AND b.year=? AND b.season=? AND b.mode IN ('classic','sabotage')
            )
            (SELECT 'invite',cast(i.id as text),'1' FROM v2.team_invite i
              JOIN v2.ranked_team t ON t.id=i.team_id
              WHERE invitee_player_id=? AND i.status='pending' AND (i.expires_at IS NULL OR i.expires_at>now())
              ORDER BY i.created_at DESC LIMIT 10)
            UNION ALL
            (SELECT 'friend',cast(id as text),'1' FROM v2.friend_request
              WHERE addressee=? AND status='pending' ORDER BY created_at DESC LIMIT 50)
            UNION ALL
            SELECT 'clip',c.id,'1' FROM clips c WHERE c.status='ready'
            UNION ALL
            SELECT 'scene',cast(o.id as text),'1' FROM mine m JOIN neuro_game_order o USING(room_id,game_number)
              WHERE o.applied_at IS NOT NULL AND ? IN (o.target_uid,o.requester_uid)
            UNION ALL
            SELECT 'pair',pair_id,room_id||'/'||game_number FROM pairs
            UNION ALL
            SELECT 'rank',b.mode||'/'||b.division_language||'/'||b.board_id,cast(r.pos as text)
              FROM boards b CROSS JOIN LATERAL (
                SELECT s.player_id,row_number() OVER (ORDER BY s.points DESC,s.player_id) AS pos
                  FROM v2.season_player_standing s WHERE s.board_id=b.board_id
                  ORDER BY s.points DESC,s.player_id LIMIT 100
              ) r WHERE r.player_id=?
            """, rs -> {
                out.put(new Subject(rs.getString(1),rs.getString(2)),rs.getString(3));
            },uid,uid,uid,id,now.year(),now.season(),id,id,uid,id);
        return out;
    }

    static List<Update> diff(Map<Subject,String> live, Map<Subject,String> seen, boolean first) {
        var result = new ArrayList<Update>();
        live.forEach((item,rev) -> {
            String before=seen.get(item);
            boolean pending=Set.of("invite","friend").contains(item.kind());
            if (before==null && !pending && (first || "rank".equals(item.kind()))) return;
            if (!rev.equals(before)) result.add(new Update(item.kind(),item.key(),rev,before));
        });
        return result;
    }

    static List<Subject> replayable(Map<Subject,String> live,Map<Subject,String> seen,boolean first) {
        var kinds=new HashSet<String>();
        return live.keySet().stream()
                .filter(k->Set.of("clip","scene","pair").contains(k.kind()))
                .filter(k->first || live.get(k).equals(seen.get(k)))
                .filter(k->kinds.add(k.kind())).toList();
    }

    @Transactional
    public List<Update> read(String uid) {return read(uid,false);}

    @Transactional
    public List<Update> read(String uid,boolean preview) {
        UUID id=ids.playerId(uid);
        boolean first=db.update("insert into hh_page_activity values (?,'init','','1') on conflict do nothing",id)>0;
        var live=current(uid,id);
        var seen=new HashMap<Subject,String>();
        db.query("select kind,subject,seen from hh_page_activity where player_id=?",rs -> {
            seen.put(new Subject(rs.getString(1),rs.getString(2)),rs.getString(3));
        },id);
        var events=diff(live,seen,first);
        List<Object[]> baseline=new ArrayList<>();
        live.forEach((item,revision)->{
            if (!seen.containsKey(item) && ("rank".equals(item.kind()) ||
                    first && !Set.of("friend","invite").contains(item.kind())))
                baseline.add(new Object[]{id,item.kind(),item.key(),revision});
        });
        if (!baseline.isEmpty()) db.batchUpdate("insert into hh_page_activity values (?,?,?,?) on conflict do nothing",baseline);
        // One atomic replay across all devices of the original owner. Never seed fake events.
        if(preview && !seen.containsKey(new Subject("preview130",""))
                && db.update("insert into hh_page_activity values (?,'preview130','','1') on conflict do nothing",id)>0){
            for(var item:replayable(live,seen,first)){
                if(db.update("delete from hh_page_activity where player_id=? and kind=? and subject=? and seen=?",
                        id,item.kind(),item.key(),live.get(item))>0)
                    events.add(new Update(item.kind(),item.key(),live.get(item),null));
            }
        }
        return events;
    }

    @Transactional
    public void seen(String uid,String kind,String key,String revision) {
        UUID id=ids.playerId(uid);
        // Never acknowledge a different game that arrived while a card was open.
        db.queryForList("select seen from hh_page_activity where player_id=? and kind='init' for update",id);
        if(!revision.equals(current(uid,id).get(new Subject(kind,key))))return;
        db.update("""
            insert into hh_page_activity values (?,?,?,?) on conflict (player_id,kind,subject)
            do update set seen=excluded.seen
            """,id,kind,key,revision);
    }
}
