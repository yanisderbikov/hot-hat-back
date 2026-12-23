package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

/**
 * One-time, transactional grant to an existing member. No email allowlist:
 * a future registration or a replacement account cannot inherit these roles.
 */
public final class V52__grant_existing_delegate extends BaseJavaMigration {
    private static final Logger LOG = LoggerFactory.getLogger(V52__grant_existing_delegate.class);

    @Override
    public void migrate(Context context) throws SQLException {
        String target = System.getenv("HOT_HAT_V52_DELEGATE_EMAIL");
        if (target == null || target.isBlank()) return;
        boolean verified = grant(context.getConnection(), target, System.getenv("HOT_HAT_OWNER_EMAIL"));
        if (verified) {
            LOG.info("SCRUM-99 verified existing member ADMIN + DELEGATE; primary owner preserved");
        } else {
            LOG.warn("SCRUM-99 no grant: require distinct existing owner and eligible member");
        }
    }

    public static boolean grant(Connection db, String targetEmail, String configuredOwner) throws SQLException {
        if (targetEmail == null || targetEmail.isBlank()) return false;
        UUID target;
        UUID owner;
        try (var find = db.prepareStatement("""
                SELECT u.player_id,
                       COALESCE((SELECT a.player_id FROM v2.user_account a
                                 WHERE a.kind = 'member' AND lower(a.email) = lower(?)),
                                (SELECT player_id FROM v2.account_role WHERE role = 'OWNER'))
                FROM v2.user_account u
                JOIN v2.legacy_id_bridge b ON b.v2_id = u.player_id AND b.kind = 'player'
                WHERE u.kind = 'member' AND lower(u.email) = lower(?)
                  AND u.password_hash IS NOT NULL AND u.member_since IS NOT NULL
                  AND NOT EXISTS (SELECT 1 FROM v2.user_ban ban
                                  WHERE ban.player_id = u.player_id AND ban.lifted_at IS NULL)
                  AND NOT EXISTS (SELECT 1 FROM v2.account_role r
                                  WHERE r.player_id = u.player_id AND r.role = 'OWNER')
                FOR UPDATE OF u
                """)) {
            find.setString(1, configuredOwner == null ? null : configuredOwner.trim());
            find.setString(2, targetEmail.trim());
            try (var row = find.executeQuery()) {
                if (!row.next()) return false;
                target = row.getObject(1, UUID.class);
                owner = row.getObject(2, UUID.class);
                if (owner == null || owner.equals(target) || row.next()) return false;
            }
        }
        try (var insert = db.prepareStatement("""
                INSERT INTO v2.account_role (player_id, role, granted_by)
                VALUES (?, 'ADMIN', ?), (?, 'DELEGATE', ?)
                ON CONFLICT (player_id, role) DO NOTHING
                """)) {
            insert.setObject(1, target);
            insert.setObject(2, owner);
            insert.setObject(3, target);
            insert.setObject(4, owner);
            insert.executeUpdate();
        }
        try (var check = db.prepareStatement("""
                SELECT count(*) FROM v2.account_role
                WHERE player_id = ? AND role IN ('ADMIN', 'DELEGATE')
                """)) {
            check.setObject(1, target);
            try (var result = check.executeQuery()) {
                if (!result.next() || result.getInt(1) != 2) {
                    throw new SQLException("SCRUM-99 incomplete delegation");
                }
            }
        }
        return true;
    }
}
