package com.mauriciotaguchi.smartbudget.infrastructure.privacy;

import com.mauriciotaguchi.smartbudget.infrastructure.ai.AiAuditService.AiAuditView;
import com.mauriciotaguchi.smartbudget.infrastructure.privacy.PrivacyService.ErasureRequest;
import com.mauriciotaguchi.smartbudget.infrastructure.privacy.PrivacyService.HolderEvent;
import com.mauriciotaguchi.smartbudget.infrastructure.security.AuthenticatedPrincipal;
import com.mauriciotaguchi.smartbudget.infrastructure.security.PrincipalAdministrationService.PrincipalView;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.json.JsonMapper;

import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static com.mauriciotaguchi.smartbudget.infrastructure.privacy.PrivacyService.PAGE_SIZE;

@Service
public class PrivacyExportService {
    public static final String SNAPSHOT = "X-Export-Snapshot";
    private final JdbcTemplate jdbc;
    private final PrivacyService privacy;
    private final JsonMapper mapper;

    public PrivacyExportService(JdbcTemplate jdbc, PrivacyService privacy, JsonMapper mapper) {
        this.jdbc = jdbc;
        this.privacy = privacy;
        this.mapper = mapper;
    }

    @Transactional(readOnly = true, isolation = Isolation.SERIALIZABLE)
    public void full(AuthenticatedPrincipal actor, OutputStream destination) {
        project(actor, -1, destination);
    }

    @Transactional(readOnly = true, isolation = Isolation.SERIALIZABLE)
    public Snapshot page(AuthenticatedPrincipal actor, int page, String expected) {
        if (page < 0) throw new IllegalArgumentException("Página inválida.");
        if (page > 0 && expected == null) {
            throw new ResponseStatusException(HttpStatus.PRECONDITION_REQUIRED,
                    "Informe X-Export-Snapshot da primeira página.");
        }
        if (expected != null && !expected.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("X-Export-Snapshot inválido.");
        }
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 indisponível.", e);
        }
        ExportPage result = project(actor, page, new DigestOutputStream(OutputStream.nullOutputStream(), digest));
        String snapshot = HexFormat.of().formatHex(digest.digest());
        if (expected != null && !expected.equals(snapshot)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Os dados mudaram. Descarte as páginas anteriores e reinicie a exportação.");
        }
        return new Snapshot(snapshot, result);
    }

    // Both routes traverse exactly the same authenticated projection. Only the requested page
    // is retained in memory. A complete export goes straight to the caller without a server copy.
    private ExportPage project(AuthenticatedPrincipal actor, int page, OutputStream destination) {
        PrincipalView account = privacy.account(actor, false);
        UUID owner = account.id();
        List<ErasureRequest> requests = privacy.openRequests(owner);
        try (JsonGenerator output = mapper.createGenerator(destination)) {
            output.writeStartObject();
            output.writePOJOProperty("account", account);
            output.writePOJOProperty("erasureRequests", requests);
            var transactions = section(output, owner, page, "transactions", """
                    SELECT id, type, transaction_amount, description, category, occurred_at, created_at
                    FROM financial_transactions WHERE owner_id = ?
                    """, "created_at, id", (rs, row) -> {
                var item = new TransactionData(rs.getObject("id", UUID.class), rs.getString("type"),
                        rs.getBigDecimal("transaction_amount").toPlainString(), rs.getString("description"),
                        rs.getString("category"), rs.getObject("occurred_at", LocalDateTime.class),
                        rs.getObject("created_at", LocalDateTime.class));
                return new Entry<>(item, item.createdAt(), item.id());
            });
            var audits = section(output, owner, page, "audits", """
                    SELECT id, channel, mode, status, created_at FROM ai_interactions WHERE owner_id = ?
                    """, "created_at, id", (rs, row) -> {
                var time = rs.getObject("created_at", OffsetDateTime.class);
                var item = new AiAuditView(rs.getLong("id"), rs.getString("channel"), rs.getString("mode"),
                        rs.getString("status"), time.toInstant());
                return new Entry<>(item, time, item.id());
            });
            var operations = section(output, owner, page, "operations", """
                    SELECT operation, resource_id, deleted, expires_at, key_hash
                    FROM financial_idempotency WHERE owner_id = ?
                    """, "expires_at, operation, key_hash", (rs, row) -> {
                var expiry = rs.getObject("expires_at", OffsetDateTime.class);
                var item = new OperationData(rs.getString("operation"), rs.getObject("resource_id", UUID.class),
                        rs.getBoolean("deleted"), expiry.toInstant());
                return new Entry<>(item, expiry, item.operation(), rs.getString("key_hash"));
            });
            var history = section(output, owner, page, "erasureHistory", """
                    SELECT event_id, request_id, status, reason_code, recorded_at, version
                    FROM privacy_erasure_events WHERE owner_id = ?
                    """, "event_id", (rs, row) ->
                    new Entry<>(PrivacyService.HOLDER_EVENT.mapRow(rs, row), rs.getLong("event_id")));
            var holds = section(output, owner, page, "auditHolds", """
                    SELECT request_id, created_at FROM privacy_audit_holds WHERE owner_id = ?
                    """, "request_id", (rs, row) -> {
                var item = new AuditHold(rs.getObject("request_id", UUID.class),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant());
                return new Entry<>(item, item.requestId());
            });
            output.writeBooleanProperty("complete", true);
            output.writeEndObject();

            return new ExportPage(page, PAGE_SIZE,
                    transactions.more() || audits.more() || operations.more() || history.more() || holds.more(), account,
                    transactions.items(), audits.items(), operations.items(), requests, history.items(), holds.items());
        }
    }

    // Only internal constants form the SQL. Each seek includes a unique tie-breaker.
    private <T> Slice<T> section(JsonGenerator output, UUID owner, int requested, String field,
                                 String projection, String order, RowMapper<Entry<T>> rowMapper) {
        output.writeArrayPropertyStart(field);
        Object[] parameters = {owner};
        List<T> selected = List.of();
        int index = 0;
        while (true) {
            String seek = "";
            if (index != 0) {
                String placeholders = String.join(", ", Collections.nCopies(parameters.length - 1, "?"));
                seek = " AND (" + order + ") > (" + placeholders + ")";
            }
            List<Entry<T>> rows = jdbc.query(projection + seek + " ORDER BY " + order + " LIMIT " + PAGE_SIZE,
                    rowMapper, parameters);
            if (rows.isEmpty()) break;
            for (Entry<T> row : rows) output.writePOJO(row.value());
            if (index == requested) selected = rows.stream().map(Entry::value).toList();
            index++;
            if (rows.size() < PAGE_SIZE) break;
            Object[] cursor = rows.get(rows.size() - 1).cursor();
            parameters = new Object[cursor.length + 1];
            parameters[0] = owner;
            System.arraycopy(cursor, 0, parameters, 1, cursor.length);
        }
        output.writeEndArray();
        return new Slice<>(selected, index > (long) requested + 1);
    }

    private record Entry<T>(T value, Object... cursor) {}
    private record Slice<T>(List<T> items, boolean more) {}
    public record Snapshot(String anchor, ExportPage body) {}
    public record ExportPage(int page, int pageSize, boolean hasNext, PrincipalView account,
                             List<TransactionData> transactions, List<AiAuditView> audits,
                             List<OperationData> operations, List<ErasureRequest> erasureRequests,
                             List<HolderEvent> erasureHistory, List<AuditHold> auditHolds) {
        @Override public String toString() { return "ExportPage[page=" + page + "]"; }
    }
    public record TransactionData(UUID id, String type, String amount, String description, String category,
                                  LocalDateTime occurredAt, LocalDateTime createdAt) {
        @Override public String toString() { return "TransactionData[redacted]"; }
    }
    public record AuditHold(UUID requestId, Instant createdAt) {}
    public record OperationData(String operation, UUID resourceId, boolean deleted, Instant expiresAt) {}
}
