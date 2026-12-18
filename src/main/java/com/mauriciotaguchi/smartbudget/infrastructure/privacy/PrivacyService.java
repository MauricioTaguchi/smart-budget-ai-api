package com.mauriciotaguchi.smartbudget.infrastructure.privacy;

import com.mauriciotaguchi.smartbudget.infrastructure.ai.AiAuditService.AiAuditView;
import com.mauriciotaguchi.smartbudget.infrastructure.security.AuthenticatedPrincipal;
import com.mauriciotaguchi.smartbudget.infrastructure.security.PrincipalAdministrationService.PrincipalView;
import com.mauriciotaguchi.smartbudget.infrastructure.security.PrincipalRole;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

@Service
public class PrivacyService {
    private static final int PAGE_SIZE = 100;
    private static final int PURGE_BATCH = 500;
    private final JdbcTemplate jdbc;
    private final int retentionDays;

    public PrivacyService(JdbcTemplate jdbc, @Value("${app.privacy.audit-retention-days:0}") int retentionDays) {
        this.jdbc = jdbc;
        this.retentionDays = retentionDays;
    }

    // Explicit projections prevent credentials, request hashes and legacy content
    // from being serialized even if persistence entities change in future.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ExportPage export(AuthenticatedPrincipal actor, int page) {
        if (page < 0) throw new IllegalArgumentException("Página inválida.");
        PrincipalView account = account(actor, false);
        long offset = (long) page * PAGE_SIZE;
        var transactions = jdbc.query("""
                SELECT id, type, transaction_amount, description, category, occurred_at, created_at
                FROM financial_transactions WHERE owner_id = ?
                ORDER BY created_at, id LIMIT ? OFFSET ?
                """, (rs, row) -> new TransactionData(rs.getObject("id", UUID.class), rs.getString("type"),
                rs.getBigDecimal("transaction_amount").toPlainString(), rs.getString("description"),
                rs.getString("category"), rs.getObject("occurred_at", LocalDateTime.class),
                rs.getObject("created_at", LocalDateTime.class)), actor.id(), PAGE_SIZE + 1, offset);
        var audits = jdbc.query("""
                SELECT id, channel, mode, status, created_at FROM ai_interactions
                WHERE owner_id = ? ORDER BY created_at, id LIMIT ? OFFSET ?
                """, (rs, row) -> new AiAuditView(rs.getLong("id"), rs.getString("channel"),
                rs.getString("mode"), rs.getString("status"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant()), actor.id(), PAGE_SIZE + 1, offset);
        var operations = jdbc.query("""
                SELECT operation, resource_id, deleted, expires_at FROM financial_idempotency
                WHERE owner_id = ? ORDER BY expires_at, operation, key_hash LIMIT ? OFFSET ?
                """, (rs, row) -> new OperationData(rs.getString("operation"), rs.getObject("resource_id", UUID.class),
                rs.getBoolean("deleted"), rs.getObject("expires_at", OffsetDateTime.class).toInstant()),
                actor.id(), PAGE_SIZE + 1, offset);
        boolean hasNext = transactions.size() > PAGE_SIZE || audits.size() > PAGE_SIZE || operations.size() > PAGE_SIZE;
        return new ExportPage(page, PAGE_SIZE, hasNext, account, transactions.stream().limit(PAGE_SIZE).toList(),
                audits.stream().limit(PAGE_SIZE).toList(), operations.stream().limit(PAGE_SIZE).toList(),
                requests(actor));
    }

    @Transactional(readOnly = true)
    public List<ErasureRequest> requests(AuthenticatedPrincipal actor) {
        return jdbc.query("""
                SELECT request_id, requested_at, status FROM privacy_erasure_requests WHERE owner_id = ?
                """, (rs, row) -> new ErasureRequest(rs.getObject("request_id", UUID.class),
                rs.getObject("requested_at", OffsetDateTime.class).toInstant(), rs.getString("status")), actor.id());
    }

    @Transactional
    public ErasureRequest requestErasure(AuthenticatedPrincipal actor) {
        account(actor, true);
        var existing = requests(actor);
        if (!existing.isEmpty()) return existing.get(0);
        jdbc.update("""
                INSERT INTO privacy_erasure_requests (owner_id, request_id, requested_at, status)
                VALUES (?, ?, CURRENT_TIMESTAMP, 'PENDING')
                """, actor.id(), UUID.randomUUID());
        return requests(actor).get(0);
    }

    @Transactional
    public void withdraw(AuthenticatedPrincipal actor, UUID requestId) {
        account(actor, true);
        int removed = jdbc.update("""
                DELETE FROM privacy_erasure_requests WHERE owner_id = ? AND request_id = ? AND status = 'PENDING'
                """, actor.id(), requestId);
        if (removed != 1) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Pedido pendente não encontrado.");
    }

    @Transactional
    public int purgeAuditBatch(AuthenticatedPrincipal actor) {
        if (account(actor, true).role() != PrincipalRole.ADMIN) throw new AccessDeniedException("Acesso negado.");
        if (retentionDays <= 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Expurgo de auditoria desativado.");
        }
        OffsetDateTime cutoff = OffsetDateTime.now(ZoneOffset.UTC).minusDays(retentionDays);
        return jdbc.update("""
                DELETE FROM ai_interactions WHERE id IN (
                    SELECT id FROM ai_interactions a WHERE created_at < ?
                    AND NOT EXISTS (SELECT 1 FROM privacy_erasure_requests r WHERE r.owner_id = a.owner_id)
                    ORDER BY created_at, id LIMIT ?
                )
                """, cutoff, PURGE_BATCH);
    }

    private PrincipalView account(AuthenticatedPrincipal actor, boolean lock) {
        // Serialize pending-request changes per owner and recheck rotations/revocations.
        String query = """
                SELECT id, username, role, active, created_at FROM auth_principals
                WHERE id = ? AND active = TRUE AND token_hash = ?
                """ + (lock ? " FOR UPDATE" : "");
        return jdbc.query(query, (rs, row) -> new PrincipalView(rs.getObject("id", UUID.class),
                rs.getString("username"), PrincipalRole.valueOf(rs.getString("role")), rs.getBoolean("active"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant()), actor.id(), actor.credentialHash())
                .stream().findFirst().orElseThrow(() -> new AccessDeniedException("Acesso negado."));
    }

    public record ExportPage(int page, int pageSize, boolean hasNext, PrincipalView account,
                             List<TransactionData> transactions, List<AiAuditView> audits,
                             List<OperationData> operations, List<ErasureRequest> erasureRequests) {
        @Override public String toString() { return "ExportPage[page=" + page + "]"; }
    }
    public record TransactionData(UUID id, String type, String amount, String description, String category,
                                  LocalDateTime occurredAt, LocalDateTime createdAt) {
        @Override public String toString() { return "TransactionData[redacted]"; }
    }
    public record OperationData(String operation, UUID resourceId, boolean deleted, Instant expiresAt) {}
    public record ErasureRequest(UUID requestId, Instant requestedAt, String status) {}
}
