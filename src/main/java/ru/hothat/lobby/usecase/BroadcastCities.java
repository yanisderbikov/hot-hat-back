package ru.hothat.lobby.usecase;

import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class BroadcastCities {
    private final JdbcTemplate db;

    public Map<String,String> lookup(Collection<String> hosts) {
        var ids = hosts.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) return Map.of();
        String params = String.join(",", Collections.nCopies(ids.size(), "?"));
        Map<String,String> result = new HashMap<>();
        db.query("SELECT uid,city_id FROM v2.broadcast_city WHERE uid IN (" + params + ")",
            rs -> { result.put(rs.getString(1),rs.getString(2)); },ids.toArray());
        return result;
    }

    public void set(String uid, String city) {
        if (city.isEmpty()) db.update("DELETE FROM v2.broadcast_city WHERE uid=?",uid);
        else db.update("""
            INSERT INTO v2.broadcast_city(uid,city_id) VALUES(?,?)
            ON CONFLICT(uid) DO UPDATE SET city_id=excluded.city_id
            """,uid,city);
    }
}
