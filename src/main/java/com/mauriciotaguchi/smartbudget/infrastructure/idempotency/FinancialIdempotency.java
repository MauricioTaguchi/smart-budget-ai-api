package com.mauriciotaguchi.smartbudget.infrastructure.idempotency;

import com.mauriciotaguchi.smartbudget.application.dto.TransactionView;
import com.mauriciotaguchi.smartbudget.domain.repository.TransactionRepository;
import com.mauriciotaguchi.smartbudget.infrastructure.ai.AiAuditService;
import com.mauriciotaguchi.smartbudget.infrastructure.security.AuthenticatedPrincipal;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

@Service
@EnableScheduling
public class FinancialIdempotency {
    public static final String HEADER = "Idempotency-Key";
    public enum Operation { CREATE, DELETE, ASSISTANT_TEXT, ASSISTANT_VOICE }

    private final JdbcTemplate jdbc;
    private final TransactionRepository repository;
    private final TransactionTemplate transaction;
    private final AiAuditService audit;

    public FinancialIdempotency(JdbcTemplate jdbc, TransactionRepository repository,
                                PlatformTransactionManager manager, AiAuditService audit) {
        this.jdbc = jdbc;
        this.repository = repository;
        this.transaction = new TransactionTemplate(manager);
        this.audit = audit;
    }

    public FinancialWrite bind(UUID owner, Operation operation, String key, String... fields) {
        // Capture the authenticated request before handing work to another thread.
        // Reading the current hash from storage here could silently adopt a rotated token.
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()
                || !(auth.getPrincipal() instanceof AuthenticatedPrincipal actor)
                || !actor.id().equals(owner) || actor.credentialHash() == null) {
            throw new AccessDeniedException("Acesso negado.");
        }
        if (key == null) return new BoundWrite(actor, operation, null, null);
        if (!key.matches("[A-Za-z0-9._~:-]{1,128}")) {
            throw new IllegalArgumentException("Idempotency-Key inválida. Envie um único identificador de até 128 caracteres.");
        }
        // Bind the request digest to the raw client nonce, not to its persisted hash.
        return new BoundWrite(actor, operation, digest("key", owner, operation, key),
                digest("request", owner, operation, key, fields));
    }

    /** Compatibility lookup for receipts issued before voice became read-only. */
    public VoiceReceipt voice(UUID owner, String key, byte[] audio) {
        String fingerprint = key == null ? "" : HexFormat.of().formatHex(sha256().digest(audio));
        var lookup = bind(owner, Operation.ASSISTANT_VOICE, key, fingerprint);
        return () -> lookup.previousAnswer().isPresent();
    }

    private static String digest(String domain, UUID owner, Operation operation, String key, String... fields) {
        MessageDigest hash = sha256();
        // Length prefixes keep e.g. ("ab", "c") distinct from ("a", "bc").
        for (String part : new String[]{domain, owner.toString(), operation.name(), key}) {
            append(hash, part);
        }
        for (String field : fields) append(hash, field);
        return HexFormat.of().formatHex(hash.digest());
    }

    private static void append(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
        digest.update(bytes);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 indisponível.", e);
        }
    }

    @Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT1M")
    public void purgeExpired() {
        jdbc.update("DELETE FROM financial_idempotency WHERE expires_at <= CURRENT_TIMESTAMP");
    }

    private record Receipt(UUID id, boolean deleted) {}
    private record StoredReceipt(String hash, Receipt receipt, OffsetDateTime expiresAt) {}

    // CURRENT_TIMESTAMP is fixed at transaction start, before the owner lock can block.
    private OffsetDateTime receiptTime() {
        return jdbc.execute((ConnectionCallback<OffsetDateTime>) connection -> {
            if ("H2".equals(connection.getMetaData().getDatabaseProductName())) {
                // Embedded H2 shares the application's clock.
                return OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
            }
            // All PostgreSQL clients must agree on the clock, even across API instances.
            try (var statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT clock_timestamp()")) {
                rows.next();
                return rows.getObject(1, OffsetDateTime.class);
            }
        });
    }

    private final class BoundWrite implements FinancialWrite {
        private final UUID owner;
        private final String credentialHash;
        private final Operation operation;
        private final String keyHash;
        private final String requestHash;

        private BoundWrite(AuthenticatedPrincipal actor, Operation operation, String keyHash, String requestHash) {
            this.owner = actor.id();
            this.credentialHash = actor.credentialHash();
            this.operation = operation;
            this.keyHash = keyHash;
            this.requestHash = requestHash;
        }

        @Override
        public TransactionView create(Supplier<TransactionView> action) {
            return transaction.execute(status -> {
                Optional<Receipt> previous = lockAndLookup(Operation.CREATE);
                if (previous.isPresent()) {
                    if (previous.get().deleted()) throw conflict();
                    return reload(previous.get().id());
                }
                TransactionView saved = action.get();
                complete(saved.id(), false);
                return saved;
            });
        }

        @Override
        public void delete(UUID id, Runnable action) {
            transaction.executeWithoutResult(status -> {
                Optional<Receipt> previous = lockAndLookup(Operation.DELETE);
                if (previous.isPresent()) {
                    if (!previous.get().equals(new Receipt(id, true))) throw conflict();
                    return;
                }
                action.run();
                complete(id, true);
            });
        }

        @Override
        public Optional<String> previousAnswer() {
            requireActiveCredential(false);
            if (keyHash == null) return Optional.empty();
            return lookup(false).map(receipt -> {
                if (receipt.deleted()) return "Transação excluída com sucesso.";
                return creationAnswer(reload(receipt.id()));
            });
        }

        @Override
        public String creationAnswer(TransactionView saved) {
            return keyHash == null ? FinancialWrite.super.creationAnswer(saved)
                    : "Transação já registrada. ID: " + saved.id();
        }

        private TransactionView reload(UUID id) {
            return repository.findByIdAndOwnerId(id, owner).map(TransactionView::from)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.GONE,
                            "O lançamento original foi excluído. Nenhuma nova transação foi criada."));
        }

        private void requireActiveCredential(boolean lock) {
            String sql = """
                    SELECT id FROM auth_principals WHERE id = ? AND active = TRUE AND token_hash = ?
                    """ + (lock ? " FOR UPDATE" : "");
            if (jdbc.queryForList(sql, UUID.class, owner, credentialHash).isEmpty()) {
                throw new AccessDeniedException("Acesso negado.");
            }
        }

        private Optional<Receipt> lockAndLookup(Operation directOperation) {
            if (operation != directOperation && operation != Operation.ASSISTANT_TEXT) {
                throw new AccessDeniedException("Operação incompatível com o canal.");
            }
            // Check under the write transaction, including when no retry key was supplied.
            // The lock is released before any further provider or audio calls.
            requireActiveCredential(true);
            if (keyHash == null) return Optional.empty();
            return lookup(true);
        }

        private Optional<Receipt> lookup(boolean writing) {
            // Lock before sampling the clock. The scheduled purge cannot remove a valid
            // receipt between the expiry decision and the replay of a financial write.
            String sql = """
                    SELECT request_hash, resource_id, deleted, expires_at FROM financial_idempotency
                    WHERE owner_id = ? AND operation = ? AND key_hash = ?
                    """ + (writing ? " FOR UPDATE" : "");
            var rows = jdbc.query(sql, (rs, n) -> new StoredReceipt(rs.getString("request_hash"),
                    new Receipt(rs.getObject("resource_id", UUID.class), rs.getBoolean("deleted")),
                    rs.getObject("expires_at", OffsetDateTime.class)), owner, operation.name(), keyHash);
            if (rows.isEmpty()) return Optional.empty();
            StoredReceipt stored = rows.get(0);
            if (!stored.expiresAt().isAfter(receiptTime())) {
                if (writing) {
                    jdbc.update("""
                            DELETE FROM financial_idempotency
                            WHERE owner_id = ? AND operation = ? AND key_hash = ?
                            """, owner, operation.name(), keyHash);
                }
                return Optional.empty();
            }
            if (!requestHash.equals(stored.hash())) throw conflict();
            return Optional.of(stored.receipt());
        }

        private void complete(UUID id, boolean deleted) {
            // This runs inside the same transaction as the mutation, even without a key.
            // A replay returns above and never attempts a second success event.
            if (operation == Operation.ASSISTANT_TEXT) audit.success(owner, "TEXT");
            if (keyHash == null) return;
            OffsetDateTime now = receiptTime();
            jdbc.update("""
                    INSERT INTO financial_idempotency
                    (owner_id, operation, key_hash, request_hash, resource_id, deleted, expires_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, owner, operation.name(), keyHash, requestHash, id, deleted, now.plusHours(24));
        }

        private ResponseStatusException conflict() {
            return new ResponseStatusException(HttpStatus.CONFLICT,
                    "Idempotency-Key já usada com outro conteúdo nesta operação.");
        }
    }
}
