package com.mauriciotaguchi.smartbudget.infrastructure.persistence;

import com.mauriciotaguchi.smartbudget.infrastructure.privacy.PrivacyService;
import com.mauriciotaguchi.smartbudget.infrastructure.privacy.PrivacyExportService;
import tools.jackson.databind.json.JsonMapper;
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
        var exports = new PrivacyExportService(jdbc, privacy, JsonMapper.builder().build());
        assertThat(exports.page(owner, 0, null).body().audits()).isEmpty();
        assertThat(exports.page(owner, 0, null).body().transactions()).hasSize(1);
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
        assertThat(exports.page(admin, 0, null).body().audits()).isEmpty();
        assertThat(exports.page(owner, 0, null).body().audits()).hasSize(2);
        privacy.withdraw(owner, pending.requestId());
        assertThat(privacy.purgeAuditBatch(admin)).isOne();
        assertThat(privacy.purgeAuditBatch(admin)).isZero();
        assertThat(exports.page(owner, 0, null).body().audits()).hasSize(1);
        assertThat(exports.page(owner, 0, null).body().transactions()).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT input_text FROM ai_interactions_legacy WHERE owner_id = ?",
                String.class, owner.id())).isEqualTo("legacy synthetic");
    }

    static void verifyV4(Connection connection, Runnable migrateToCurrent) {
        var jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
        var owner = principal(jdbc, PrincipalRole.USER);
        var admin = principal(jdbc, PrincipalRole.ADMIN);
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        OffsetDateTime opened = OffsetDateTime.parse("2025-01-12T14:15:16Z");
        jdbc.update("""
                INSERT INTO privacy_erasure_requests (owner_id, request_id, requested_at, status)
                VALUES (?, ?, ?, 'PENDING'), (?, ?, ?, 'IN_REVIEW')
                """, admin.id(), first, opened, owner.id(), second, opened);
        migrateToCurrent.run();
        migrateToCurrent.run();

        var privacy = new PrivacyService(jdbc, 5);
        assertThat(privacy.requests(admin)).containsExactly(
                new PrivacyService.ErasureRequest(first, opened.toInstant(), "PENDING"));
        assertThat(privacy.requests(owner)).containsExactly(
                new PrivacyService.ErasureRequest(second, opened.toInstant(), "IN_REVIEW"));
        assertThat(privacy.queue(admin, 0).items()).hasSize(2)
                .allMatch(request -> request.version() == 0 && request.reviewerId() == null);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM privacy_erasure_events WHERE reason_code = 'LEGACY_IMPORT' AND actor_id IS NULL
                """, Integer.class)).isEqualTo(2);
        assertThat(privacy.claim(admin, second, 0).reviewerId()).isEqualTo(admin.id());
        privacy.withdraw(admin, first);
        assertThat(privacy.history(admin, 0).items()).extracting(PrivacyService.HolderEvent::status)
                .containsExactly("PENDING", "WITHDRAWN");
        assertThat(privacy.decide(admin, second, 1, "DENIED", "LEGAL_OBLIGATION").version()).isEqualTo(2);
        jdbc.update("""
                INSERT INTO ai_interactions (owner_id, channel, mode, status, created_at)
                VALUES (?, 'TEXT', 'demo', 'SUCCESS', ?)
                """, owner.id(), opened);
        assertThat(privacy.purgeAuditBatch(admin)).isZero();
        assertThat(privacy.history(owner, 0).items()).extracting(PrivacyService.HolderEvent::reasonCode)
                .containsExactly("LEGACY_IMPORT", "CLAIMED", "LEGAL_OBLIGATION");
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
