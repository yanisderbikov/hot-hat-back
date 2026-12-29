package ru.hothat.profile.store;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import ru.hothat.common.identity.LegacyIdBridge;

import java.util.List;

@Component
@RequiredArgsConstructor
public class GuideStore {
    private final JdbcTemplate db;
    private final LegacyIdBridge ids;

    public List<String> sections(String uid) {
        return db.queryForList("select section from player_guide where player_id=?",String.class,ids.playerId(uid));
    }

    public void record(String uid,String section,boolean enabled) {
        var id=ids.playerId(uid);
        if (enabled && "off".equals(section)) {
            db.update("delete from player_guide where player_id=? and section='off'",id);
        } else {
            db.update("insert into player_guide(player_id,section) values (?,?) on conflict do nothing",id,section);
        }
    }
}
