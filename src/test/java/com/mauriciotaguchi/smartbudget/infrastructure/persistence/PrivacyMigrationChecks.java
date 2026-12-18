package com.mauriciotaguchi.smartbudget.infrastructure.persistence;

import com.mauriciotaguchi.smartbudget.infrastructure.privacy.PrivacyService;
import com.mauriciotaguchi.smartbudget.infrastructure.security.AuthenticatedPrincipal;
import com.mauriciotaguchi.smartbudget.infrastructure.security.PrincipalRole;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.access.AccessDeniedException;

import java.sql.Connection;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class PrivacyMigrationChecks {
    private PrivacyMigrationChecks() {}

    static void verify(Connection connection, Runnable migrateToCurrent) {
        var jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
        var owner = principal(jdbc, PrincipalRole.USER);
        var admin = principal(jdbc, PrincipalRole.ADMIN);
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.update("""
                INSERT INTO ai_interactions (owner_id, channel, mode, input_text, status, created_at)
                VALUES (?, 'VOICE', 'demo', 'legacy synthetic', 'ERROR', CURRENT_TIMESTAMP)
                """, owner.id());
        jdbc.update("""
                INSERT INTO financial_transactions
                    (id, owner_id, type, transaction_amount, description, category, occurred_at, created_at)
                VALUES (?, ?, 'EXPENSE', 11.00, 'synthetic', 'TEST', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """, UUID.randomUUID(), owner.id());
        migrateToCurrent.run();

        var privacy = new PrivacyService(jdbc, 5);
        assertThat(privacy.export(owner, 0).audits()).isEmpty();
        assertThat(privacy.export(owner, 0).transactions()).hasSize(1);
        assertThatThrownBy(() -> privacy.purgeAuditBatch(owner)).isInstanceOf(AccessDeniedException.class);
        var invalid = new AuthenticatedPrincipal(admin.id(), admin.username(), admin.role(), "revoked");
        assertThatThrownBy(() -> privacy.purgeAuditBatch(invalid)).isInstanceOf(AccessDeniedException.class);

        String insert = """
                INSERT INTO ai_interactions (owner_id, channel, mode, status, created_at)
                VALUES (?, 'VOICE', 'demo', 'ERROR', ?)
                """;
        jdbc.update(insert, owner.id(), now);
        jdbc.update(insert, owner.id(), now.minusDays(10));
        jdbc.update(insert, admin.id(), now.minusDays(10));
        var pending = privacy.requestErasure(owner);
        assertThat(privacy.purgeAuditBatch(admin)).isOne();
        assertThat(privacy.export(admin, 0).audits()).isEmpty();
        assertThat(privacy.export(owner, 0).audits()).hasSize(2);
        privacy.withdraw(owner, pending.requestId());
        assertThat(privacy.purgeAuditBatch(admin)).isOne();
        assertThat(privacy.purgeAuditBatch(admin)).isZero();
        assertThat(privacy.export(owner, 0).audits()).hasSize(1);
        assertThat(privacy.export(owner, 0).transactions()).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT input_text FROM ai_interactions_legacy WHERE owner_id = ?",
                String.class, owner.id())).isEqualTo("legacy synthetic");
    }

    private static AuthenticatedPrincipal principal(JdbcTemplate jdbc, PrincipalRole role) {
        var actor = new AuthenticatedPrincipal(UUID.randomUUID(), role.name(), role, UUID.randomUUID().toString());
        jdbc.update("""
                INSERT INTO auth_principals (id, username, role, active, token_hash, created_at)
                VALUES (?, ?, ?, TRUE, ?, CURRENT_TIMESTAMP)
                """, actor.id(), actor.username(), role.name(), actor.credentialHash());
        return actor;
    }
}
