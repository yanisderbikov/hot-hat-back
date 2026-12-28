package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;

/** A one-time grant to an existing player ID. Never persist an email allowlist. */
public final class V62__delegate_to_existing_member extends BaseJavaMigration {
    private static final Logger LOG = LoggerFactory.getLogger(V62__delegate_to_existing_member.class);

    @Override
    public void migrate(Context context) throws SQLException {
        String email = System.getenv("HOT_HAT_V62_DELEGATE_EMAIL");
        if (email == null || email.isBlank()) return;
        var db = context.getConnection();
        String owner = System.getenv("HOT_HAT_OWNER_EMAIL");
        boolean alreadyGranted;
        try (var find = db.prepareStatement("""
                SELECT EXISTS (SELECT 1 FROM v2.account_role r
                               WHERE r.player_id = u.player_id AND r.role = 'OWNER'),
                       (SELECT count(*) FROM v2.account_role r
                        WHERE r.player_id = u.player_id AND r.role IN ('ADMIN', 'DELEGATE'))
                FROM v2.user_account u
                WHERE u.kind = 'member' AND lower(u.email) = lower(?)
                FOR UPDATE OF u
                """)) {
            find.setString(1, email.trim());
            try (var row = find.executeQuery()) {
                if (!row.next()) {
                    LOG.warn("SCRUM-120 skipped: no registered member");
                    return;
                }
                if (row.getBoolean(1) || (owner != null && owner.trim().equalsIgnoreCase(email.trim()))) {
                    LOG.info("SCRUM-120 primary owner unchanged");
                    return;
                }
                alreadyGranted = row.getInt(2) == 2;
                if (row.next()) {
                    LOG.warn("SCRUM-120 skipped: ambiguous account");
                    return;
                }
            }
        }

        // Reuse the same eligibility checks, idempotent inserts and readback as V52.
        if (V52__grant_existing_delegate.grant(db, email, owner)) {
            LOG.info("SCRUM-120 verified ADMIN + DELEGATE for existing member, primary owner preserved, alreadyGranted={}", alreadyGranted);
        } else {
            LOG.warn("SCRUM-120 skipped: member or primary owner ineligible");
        }
    }
}
