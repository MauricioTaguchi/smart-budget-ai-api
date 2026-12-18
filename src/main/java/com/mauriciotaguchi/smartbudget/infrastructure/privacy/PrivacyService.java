package com.mauriciotaguchi.smartbudget.infrastructure.privacy;

import com.mauriciotaguchi.smartbudget.infrastructure.security.AuthenticatedPrincipal;
import com.mauriciotaguchi.smartbudget.infrastructure.security.PrincipalAdministrationService.PrincipalView;
import com.mauriciotaguchi.smartbudget.infrastructure.security.PrincipalRole;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public class PrivacyService {
    static final int PAGE_SIZE = 100;
    private static final int PURGE_BATCH = 500;
    private final JdbcTemplate jdbc;
    private final int retentionDays;

    public PrivacyService(JdbcTemplate jdbc, @Value("${app.privacy.audit-retention-days:0}") int retentionDays) {
        this.jdbc = jdbc;
        this.retentionDays = retentionDays;
    }

    @Transactional(readOnly = true)
    public List<ErasureRequest> requests(AuthenticatedPrincipal actor) {
        account(actor, false);
        return openRequests(actor.id());
    }

    List<ErasureRequest> openRequests(UUID owner) {
        return jdbc.query("""
                SELECT request_id, requested_at, status FROM privacy_erasure_requests WHERE owner_id = ?
                """, (rs, row) -> new ErasureRequest(rs.getObject("request_id", UUID.class),
                rs.getObject("requested_at", OffsetDateTime.class).toInstant(), rs.getString("status")), owner);
    }

    @Transactional
    public ErasureRequest requestErasure(AuthenticatedPrincipal actor) {
        beginChange(actor, false);
        var existing = openRequests(actor.id());
        if (!existing.isEmpty()) return existing.get(0);
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO privacy_erasure_requests (owner_id, request_id, requested_at, status)
                VALUES (?, ?, CURRENT_TIMESTAMP, 'PENDING')
                """, actor.id(), id);
        event(actor.id(), id, actor.id(), 0, "PENDING", "REQUESTED_BY_HOLDER");
        return openRequests(actor.id()).get(0);
    }

    @Transactional
    public void withdraw(AuthenticatedPrincipal actor, UUID requestId) {
        beginChange(actor, false);
        int removed = jdbc.update("""
                DELETE FROM privacy_erasure_requests WHERE owner_id = ? AND request_id = ? AND status = 'PENDING'
                """, actor.id(), requestId);
        if (removed != 1) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Pedido pendente não encontrado.");
        event(actor.id(), requestId, actor.id(), 1, "WITHDRAWN", "WITHDRAWN_BY_HOLDER");
    }

    @Transactional
    public int purgeAuditBatch(AuthenticatedPrincipal actor) {
        beginChange(actor, true);
        if (retentionDays <= 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Expurgo de auditoria desativado.");
        }
        OffsetDateTime cutoff = OffsetDateTime.now(ZoneOffset.UTC).minusDays(retentionDays);
        return jdbc.update("""
                DELETE FROM ai_interactions WHERE id IN (
                    SELECT id FROM ai_interactions a WHERE created_at < ?
                    AND NOT EXISTS (SELECT 1 FROM privacy_erasure_requests r WHERE r.owner_id = a.owner_id)
                    AND NOT EXISTS (SELECT 1 FROM privacy_audit_holds h WHERE h.owner_id = a.owner_id)
                    ORDER BY created_at, id LIMIT ?
                )
                """, cutoff, PURGE_BATCH);
    }

    PrincipalView account(AuthenticatedPrincipal actor, boolean lock) {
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

    private static final Set<String> DENIAL_REASONS =
            Set.of("LEGAL_OBLIGATION", "ACTIVE_DISPUTE", "IDENTITY_NOT_VERIFIED");
    private static final RowMapper<Review> REVIEW = (rs, row) ->
            new Review(rs.getObject("request_id", UUID.class), rs.getObject("owner_id", UUID.class),
                    rs.getObject("requested_at", OffsetDateTime.class).toInstant(), rs.getString("status"),
                    rs.getObject("reviewer_id", UUID.class), rs.getInt("version"));
    static final RowMapper<HolderEvent> HOLDER_EVENT = (rs, row) ->
            new HolderEvent(rs.getObject("request_id", UUID.class), rs.getString("status"),
                    rs.getString("reason_code"), rs.getObject("recorded_at", OffsetDateTime.class).toInstant(),
                    rs.getInt("version"));
    private static final RowMapper<ReviewEvent> REVIEW_EVENT = (rs, row) ->
            new ReviewEvent(rs.getObject("request_id", UUID.class), rs.getObject("owner_id", UUID.class),
                    rs.getObject("actor_id", UUID.class), rs.getString("status"), rs.getString("reason_code"),
                    rs.getObject("recorded_at", OffsetDateTime.class).toInstant(), rs.getInt("version"));

    @Transactional(readOnly = true)
    public Page<HolderEvent> history(AuthenticatedPrincipal actor, int page) {
        account(actor, false);
        return page(page, jdbc.query("""
                SELECT request_id, status, reason_code, recorded_at, version FROM privacy_erasure_events
                WHERE owner_id = ? ORDER BY event_id LIMIT ? OFFSET ?
                """, HOLDER_EVENT, actor.id(), PAGE_SIZE + 1, offset(page)));
    }

    @Transactional(readOnly = true)
    public Page<Review> queue(AuthenticatedPrincipal actor, int page) {
        requireAdmin(account(actor, false));
        return page(page, jdbc.query("""
                SELECT request_id, owner_id, requested_at, status, reviewer_id, version
                FROM privacy_erasure_requests ORDER BY requested_at, request_id LIMIT ? OFFSET ?
                """, REVIEW, PAGE_SIZE + 1, offset(page)));
    }

    @Transactional(readOnly = true)
    public Page<ReviewEvent> reviewHistory(AuthenticatedPrincipal actor, UUID requestId, int page) {
        requireAdmin(account(actor, false));
        var events = jdbc.query("""
                SELECT request_id, owner_id, actor_id, status, reason_code, recorded_at, version
                FROM privacy_erasure_events WHERE request_id = ? ORDER BY version LIMIT ? OFFSET ?
                """, REVIEW_EVENT, requestId, PAGE_SIZE + 1, offset(page));
        if (events.isEmpty() && page == 0) throw missing();
        return page(page, events);
    }

    @Transactional
    public Review claim(AuthenticatedPrincipal actor, UUID requestId, Integer expectedVersion) {
        Review request = reviewForChange(actor, requestId, expectedVersion);
        if (request.reviewerId() != null && !jdbc.queryForList("""
                SELECT id FROM auth_principals WHERE id = ? AND active = TRUE AND role = 'ADMIN' FOR UPDATE
                """, UUID.class, request.reviewerId()).isEmpty()) {
            throw conflict();
        }
        int changed = jdbc.update("""
                UPDATE privacy_erasure_requests SET reviewer_id = ?, status = 'IN_REVIEW', version = version + 1
                WHERE request_id = ? AND owner_id = ? AND version = ?
                """, actor.id(), requestId, request.ownerId(), expectedVersion);
        if (changed != 1) throw conflict();
        event(request.ownerId(), requestId, actor.id(), expectedVersion + 1, "IN_REVIEW", "CLAIMED");
        return current(requestId);
    }

    @Transactional
    public ReviewEvent decide(AuthenticatedPrincipal actor, UUID requestId, Integer expectedVersion,
                              String decision, String reasonCode) {
        Review request = reviewForChange(actor, requestId, expectedVersion);
        if (!"IN_REVIEW".equals(request.status()) || request.reviewerId() == null) throw conflict();
        if (!actor.id().equals(request.reviewerId())) throw new AccessDeniedException("Revisão atribuída a outra conta.");
        boolean approved = "APPROVED".equals(decision) && "NO_RETENTION_REQUIRED".equals(reasonCode);
        boolean denied = "DENIED".equals(decision) && reasonCode != null && DENIAL_REASONS.contains(reasonCode);
        if (!approved && !denied) throw new IllegalArgumentException("Decisão e motivo incompatíveis.");

        int changed = jdbc.update("""
                DELETE FROM privacy_erasure_requests
                WHERE request_id = ? AND owner_id = ? AND reviewer_id = ? AND version = ? AND status = 'IN_REVIEW'
                """, requestId, request.ownerId(), actor.id(), expectedVersion);
        if (changed != 1) throw conflict();
        event(request.ownerId(), requestId, actor.id(), expectedVersion + 1, decision, reasonCode);
        if (!"IDENTITY_NOT_VERIFIED".equals(reasonCode)) {
            jdbc.update("""
                    INSERT INTO privacy_audit_holds (request_id, owner_id, created_at) VALUES (?, ?, CURRENT_TIMESTAMP)
                    """, requestId, request.ownerId());
        }
        return jdbc.queryForObject("""
                SELECT request_id, owner_id, actor_id, status, reason_code, recorded_at, version
                FROM privacy_erasure_events WHERE request_id = ? AND version = ?
                """, REVIEW_EVENT, requestId, expectedVersion + 1);
    }

    private Review reviewForChange(AuthenticatedPrincipal actor, UUID requestId, Integer expectedVersion) {
        beginChange(actor, true);
        if (expectedVersion == null || expectedVersion < 0) throw new IllegalArgumentException("Versão inválida.");
        Review request = current(requestId);
        if (request.ownerId().equals(actor.id())) throw new AccessDeniedException("Solicite revisão independente.");
        if (request.version() != expectedVersion) throw conflict();
        return request;
    }

    private Review current(UUID requestId) {
        return jdbc.query("""
                SELECT request_id, owner_id, requested_at, status, reviewer_id, version
                FROM privacy_erasure_requests WHERE request_id = ? FOR UPDATE
                """, REVIEW, requestId).stream().findFirst().orElseThrow(PrivacyService::missing);
    }

    private void event(UUID owner, UUID id, UUID actor, int version, String status, String reason) {
        jdbc.update("""
                INSERT INTO privacy_erasure_events (owner_id, request_id, actor_id, version, status, reason_code, recorded_at)
                VALUES (?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)
                """, owner, id, actor, version, status, reason);
    }

    // Retention and queue changes acquire this lock first, protecting the transition
    // from an open request to a separate hold until both changes have committed.
    private void beginChange(AuthenticatedPrincipal actor, boolean admin) {
        jdbc.queryForObject("SELECT id FROM privacy_review_lock WHERE id = 1 FOR UPDATE", Integer.class);
        PrincipalView current = account(actor, true);
        if (admin) requireAdmin(current);
    }

    private static void requireAdmin(PrincipalView current) {
        if (current.role() != PrincipalRole.ADMIN) throw new AccessDeniedException("Acesso negado.");
    }

    private static long offset(int page) {
        if (page < 0) throw new IllegalArgumentException("Página inválida.");
        return (long) page * PAGE_SIZE;
    }

    private static <T> Page<T> page(int number, List<T> rows) {
        return new Page<>(number, rows.size() > PAGE_SIZE, rows.stream().limit(PAGE_SIZE).toList());
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Pedido não encontrado.");
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "A revisão mudou. Consulte a fila novamente.");
    }

    public record Page<T>(int page, boolean hasNext, List<T> items) {}
    public record ErasureRequest(UUID requestId, Instant requestedAt, String status) {}
    public record Review(UUID requestId, UUID ownerId, Instant requestedAt, String status, UUID reviewerId, int version) {}
    public record HolderEvent(UUID requestId, String status, String reasonCode, Instant recordedAt, int version) {}
    public record ReviewEvent(UUID requestId, UUID ownerId, UUID actorId, String status, String reasonCode,
                              Instant recordedAt, int version) {}
}
