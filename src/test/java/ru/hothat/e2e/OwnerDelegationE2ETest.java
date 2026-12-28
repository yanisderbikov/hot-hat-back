package ru.hothat.e2e;

import db.migration.V52__grant_existing_delegate;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import ru.hothat.e2e.support.E2ETest;
import ru.hothat.e2e.support.Player;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class OwnerDelegationE2ETest extends E2ETest {
    @Test
    void delegatesOnlyToExistingMemberAndPreservesPrimaryAndOrdinaryAdmin() throws Exception {
        Player primary = register("Primary");
        Player second = register("Second");
        Player admin = register("Ordinary");
        Player player = register("Another");
        var db = new JdbcTemplate(database());
        db.update("""
                INSERT INTO v2.account_role (player_id, role)
                SELECT player_id, 'ADMIN' FROM v2.user_account WHERE email IN (?, ?)
                """, primary.email(), admin.email());
        db.update("""
                INSERT INTO v2.account_role (player_id, role)
                SELECT player_id, 'OWNER' FROM v2.user_account WHERE email = ?
                """, primary.email());
        try (var connection = database().getConnection()) {
            connection.setAutoCommit(false);
            assertThat(V52__grant_existing_delegate.grant(connection, "absent@example.test", primary.email())).isFalse();
            assertThat(V52__grant_existing_delegate.grant(connection, primary.email(), primary.email())).isFalse();
            assertThat(V52__grant_existing_delegate.grant(connection, "SECOND@e2e.test", primary.email())).isTrue();
            assertThat(V52__grant_existing_delegate.grant(connection, second.email(), null)).isTrue();
            connection.commit();
        }
        assertThat(db.queryForObject("""
                SELECT email FROM v2.account_role JOIN v2.user_account USING (player_id)
                WHERE role = 'OWNER'
                """, String.class)).isEqualTo(primary.email());
        verify(primary, true, true);
        verify(second, true, true);
        verify(admin, true, false);
        verify(player, false, false);
        db.update("DELETE FROM v2.account_role WHERE role = 'DELEGATE'");
        verify(second, true, false);
    }

    private void verify(Player user, boolean admin, boolean owner) {
        var me = api.get("/api/v2/auth/me", user.token());
        assertThat(me.status()).isEqualTo(200);
        assertThat(me.at("/account/admin").booleanValue()).isEqualTo(admin);
        assertThat(me.at("/account/owner").booleanValue()).isEqualTo(owner);
        var quota = api.get("/api/v2/profile/me/sabotage-entitlement", user.token());
        assertThat(quota.status()).isEqualTo(200);
        assertThat(quota.at("/entitlement/unlimited").isBoolean()).isTrue();
        assertThat(quota.at("/entitlement/unlimited").booleanValue()).isEqualTo(owner);
        if (owner) {
            var use = api.post("/api/v2/profile/me/sabotage-entitlement/consumptions", user.token(),
                    Map.of("roomId", "hat-0f3a9c1d7b2e5480", "gameNumber", 1));
            assertThat(use.status()).isEqualTo(200);
            assertThat(use.at("/consumed").booleanValue()).isFalse();
            assertThat(use.at("/entitlement/unlimited").booleanValue()).isTrue();
        }
        assertThat(api.get("/api/v2/admin/users", user.token()).status()).isEqualTo(owner ? 200 : 403);
    }
}
