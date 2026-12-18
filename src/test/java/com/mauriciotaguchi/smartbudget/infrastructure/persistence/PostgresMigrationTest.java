package com.mauriciotaguchi.smartbudget.infrastructure.persistence;

import com.mauriciotaguchi.smartbudget.domain.repository.TransactionRepository;
import com.mauriciotaguchi.smartbudget.infrastructure.ai.AiAuditService;
import com.mauriciotaguchi.smartbudget.infrastructure.idempotency.FinancialIdempotency;
import com.mauriciotaguchi.smartbudget.infrastructure.security.AuthenticatedPrincipal;
import com.mauriciotaguchi.smartbudget.infrastructure.security.PrincipalRole;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

@EnabledIfEnvironmentVariable(named = "TEST_POSTGRES_URL", matches = ".+")
class PostgresMigrationTest {

    private String url;
    private String username;
    private String password;
    private String schema;
    private Connection connection;

    @BeforeEach
    void createIsolatedLocalTestSchema() throws SQLException {
        url = System.getenv("TEST_POSTGRES_URL");
        if (!url.matches("jdbc:postgresql://(127\\.0\\.0\\.1|localhost):[0-9]+/smartbudget_ci")) {
            throw new IllegalArgumentException("Only an explicit local smartbudget_ci test database is allowed");
        }
        username = System.getenv("TEST_POSTGRES_USERNAME");
        password = System.getenv("TEST_POSTGRES_PASSWORD");
        schema = "lgpd_test_" + UUID.randomUUID().toString().replace("-", "");
        connection = DriverManager.getConnection(url, username, password);
        execute("CREATE SCHEMA " + schema);
        connection.setSchema(schema);
    }

    @AfterEach
    void removeOnlyThisTestSchema() throws SQLException {
        if (connection != null) {
            try {
                if (schema != null && schema.matches("lgpd_test_[0-9a-f]{32}")) {
                    execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
                }
            } finally {
                connection.close();
            }
        }
    }

    @Test
    void freshPostgresSchemaMigratesWithoutCreatingAnAnonymousOwner() throws SQLException {
        Flyway flyway = configuration().load();
        flyway.migrate();
        flyway.validate();

        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("5");
        assertThat(count("SELECT COUNT(*) FROM auth_principals")).isZero();
        assertThat(count("SELECT COUNT(*) FROM auth_administration_lock WHERE id = 1")).isOne();
        assertThat(count("SELECT COUNT(*) FROM financial_transactions")).isZero();
        assertThat(count("SELECT COUNT(*) FROM ai_interactions")).isZero();
    }

    @Test
    void receiptUsesTheDatabaseClockAfterTheWriteEvenInAnOlderTransaction() {
        configuration().load().migrate();
        var dataSource = new SingleConnectionDataSource(connection, true);
        var jdbc = new JdbcTemplate(dataSource);
        var manager = new DataSourceTransactionManager(dataSource);
        var service = new FinancialIdempotency(jdbc, mock(TransactionRepository.class), manager, mock(AiAuditService.class));
        UUID owner = UUID.randomUUID();
        UUID id = UUID.randomUUID();
        UUID nextId = UUID.randomUUID();
        var actor = new AuthenticatedPrincipal(owner, "owner", PrincipalRole.USER, "a".repeat(64));
        jdbc.update("""
                INSERT INTO auth_principals (id, username, role, active, token_hash, created_at)
                VALUES (?, 'owner', 'USER', TRUE, ?, CURRENT_TIMESTAMP)
                """, owner, actor.credentialHash());
        jdbc.update("""
                INSERT INTO financial_transactions
                    (id, owner_id, type, transaction_amount, description, category, occurred_at, created_at)
                VALUES (?, ?, 'EXPENSE', 12.34, 'First', 'TEST', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP),
                       (?, ?, 'EXPENSE', 56.78, 'Second', 'TEST', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """, id, owner, nextId, owner);
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new UsernamePasswordAuthenticationToken(actor, null, List.of()));
        SecurityContextHolder.setContext(context);
        try {
            var write = service.bind(owner, FinancialIdempotency.Operation.DELETE, "retry", id.toString());
            new TransactionTemplate(manager).executeWithoutResult(status -> {
                // PostgreSQL freezes CURRENT_TIMESTAMP at the start of this outer transaction.
                var beforeWrite = jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class);
                write.delete(id, () -> assertThat(jdbc.update(
                        "DELETE FROM financial_transactions WHERE id = ? AND owner_id = ?", id, owner)).isOne());
                var expires = jdbc.queryForObject("SELECT expires_at FROM financial_idempotency", OffsetDateTime.class);
                var afterWrite = jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class);
                assertThat(expires).isBetween(beforeWrite.plusHours(24), afterWrite.plusHours(24));
                jdbc.update("UPDATE financial_idempotency SET expires_at = clock_timestamp()");
                assertThat(write.previousAnswer()).isEmpty();
                var next = service.bind(owner, FinancialIdempotency.Operation.DELETE, "retry", nextId.toString());
                next.delete(nextId, () -> assertThat(jdbc.update(
                        "DELETE FROM financial_transactions WHERE id = ? AND owner_id = ?", nextId, owner)).isOne());
                assertThat(jdbc.queryForObject("SELECT resource_id FROM financial_idempotency", UUID.class))
                        .isEqualTo(nextId);
            });
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void legacyPostgresRequiresExplicitBaselineAndPreservesUnassignedRecords() throws Exception {
        try (InputStream input = Objects.requireNonNull(getClass().getResourceAsStream(
                "/db/migration/V1__original_financial_schema.sql"))) {
            String legacyDdl = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            for (String statement : legacyDdl.split(";")) {
                if (!statement.isBlank()) {
                    execute(statement);
                }
            }
        }
        UUID transactionId = UUID.randomUUID();
        execute("INSERT INTO financial_transactions "
                + "(id, type, transaction_amount, description, category, occurred_at, created_at) "
                + "VALUES ('" + transactionId + "', 'EXPENSE', 12.34, 'synthetic legacy record', "
                + "'TEST', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)");
        execute("INSERT INTO ai_interactions (channel, mode, input_text, response_text, status, created_at) "
                + "VALUES ('TEXT', 'demo', 'synthetic legacy request', 'synthetic response', 'SUCCESS', CURRENT_TIMESTAMP)");

        assertThatThrownBy(() -> configuration().load().migrate()).isInstanceOf(FlywayException.class);
        assertThat(count("SELECT COUNT(*) FROM financial_transactions WHERE transaction_amount = 12.34")).isOne();

        Flyway reviewedMigration = configuration().baselineVersion("1").load();
        reviewedMigration.baseline();
        reviewedMigration.migrate();
        reviewedMigration.validate();

        // A normal restart after the explicit baseline must leave the original rows untouched.
        Flyway restart = configuration().load();
        assertThat(restart.migrate().migrationsExecuted).isZero();
        restart.validate();
        assertThat(count("SELECT COUNT(*) FROM ai_interactions")).isZero();
        assertThat(count("SELECT COUNT(*) FROM privacy_erasure_requests")).isZero();
        assertThatThrownBy(() -> execute("SELECT input_text FROM ai_interactions")).isInstanceOf(SQLException.class);
        assertThat(count("SELECT COUNT(*) FROM financial_transactions")).isOne();
        assertThat(count("SELECT COUNT(*) FROM ai_interactions_legacy")).isOne();
        assertThat(count("SELECT COUNT(*) FROM financial_transactions WHERE owner_id IS NULL "
                + "AND description = 'synthetic legacy record' AND transaction_amount = 12.34")).isOne();
        assertThat(count("SELECT COUNT(*) FROM ai_interactions_legacy WHERE owner_id IS NULL "
                + "AND input_text = 'synthetic legacy request'")).isOne();
        UUID unrelatedOwner = UUID.randomUUID();
        assertThat(count("SELECT COUNT(*) FROM financial_transactions WHERE owner_id = '" + unrelatedOwner + "'")).isZero();
        assertThat(count("SELECT COUNT(*) FROM ai_interactions_legacy WHERE owner_id = '" + unrelatedOwner + "'")).isZero();
        assertThatThrownBy(() -> execute("UPDATE financial_transactions SET owner_id = '" + unrelatedOwner + "'"))
                .isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> execute("UPDATE ai_interactions_legacy SET owner_id = '" + unrelatedOwner + "'"))
                .isInstanceOf(SQLException.class);
    }

    @Test
    void v4PendingAndUnassignedReviewsSurviveUpgradeAndRestart() {
        configuration().target("4").load().migrate();
        PrivacyMigrationChecks.verifyV4(connection, () -> configuration().load().migrate());
        assertThat(configuration().load().migrate().migrationsExecuted).isZero();
    }

    @Test
    void ownedV2HistoryStaysQuarantinedAndPurgeRespectsOpenRequests() {
        configuration().target("2").load().migrate();
        PrivacyMigrationChecks.verify(connection, () -> configuration().load().migrate());
    }

    private FluentConfiguration configuration() {
        return Flyway.configure()
                .dataSource(url, username, password)
                .schemas(schema)
                .defaultSchema(schema)
                .createSchemas(false)
                .baselineOnMigrate(false)
                .cleanDisabled(true)
                .locations("classpath:db/migration");
    }

    private void execute(String sql) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private long count(String sql) throws SQLException {
        try (var statement = connection.createStatement(); var result = statement.executeQuery(sql)) {
            result.next();
            return result.getLong(1);
        }
    }
}
