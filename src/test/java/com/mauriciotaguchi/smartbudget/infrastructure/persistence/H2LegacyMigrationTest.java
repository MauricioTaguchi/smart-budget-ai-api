package com.mauriciotaguchi.smartbudget.infrastructure.persistence;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.util.Objects;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;

class H2LegacyMigrationTest {
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void bundledH2IsVerifiedByFlywayAndHistoryIsChecked(CapturedOutput output) throws Exception {
        String url = "jdbc:h2:mem:compatibility_" + UUID.randomUUID();
        try (var connection = DriverManager.getConnection(url, "sa", "");
             var sql = connection.createStatement()) {
            var flyway = Flyway.configure().dataSource(url, "sa", "").load();
            assertThat(flyway.migrate().migrationsExecuted).isPositive();
            flyway.validate();
            assertThat(flyway.migrate().migrationsExecuted).isZero();
            assertThat(output.getAll()).contains("jdbc:h2:")
                    .doesNotContain("latest verified version of H2", "newer than the version Flyway");

            // Simulate a changed migration in this disposable history only.
            assertThat(sql.executeUpdate("""
                    UPDATE "flyway_schema_history" SET "checksum" = "checksum" + 1 WHERE "version" = '1'
                    """)).isOne();
            assertThatThrownBy(flyway::validate).isInstanceOf(FlywayException.class)
                    .hasMessageMatching("(?is).*checksum.*");
        }
    }

    @Test
    void v4PendingAndUnassignedReviewsSurviveUpgradeAndRestart() throws Exception {
        String url = "jdbc:h2:mem:erasure_" + UUID.randomUUID();
        try (var connection = DriverManager.getConnection(url, "sa", "")) {
            var datasource = new SingleConnectionDataSource(connection, true);
            Flyway.configure().dataSource(datasource).target("4").load().migrate();
            PrivacyMigrationChecks.verifyV4(connection, () -> Flyway.configure().dataSource(datasource).load().migrate());
            assertThat(Flyway.configure().dataSource(datasource).load().migrate().migrationsExecuted).isZero();
        }
    }

    @Test
    void ownedV2HistoryStaysQuarantinedAndPurgeRespectsOpenRequests() throws Exception {
        String url = "jdbc:h2:mem:owned_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (var connection = DriverManager.getConnection(url, "sa", "")) {
            // H2 in memory retains the creating session for CHECK expressions.
            var datasource = new SingleConnectionDataSource(connection, true);
            Flyway.configure().dataSource(datasource).target("2").load().migrate();
            PrivacyMigrationChecks.verify(connection, () -> Flyway.configure().dataSource(datasource).load().migrate());
        }
    }

    @Test
    void nonVersionedLegacyDataRequiresExplicitBaselineAndKeepsNullOwnership() throws Exception {
        String url = "jdbc:h2:mem:legacy_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (var connection = DriverManager.getConnection(url, "sa", "");
             var statement = connection.createStatement();
             var source = Objects.requireNonNull(getClass().getResourceAsStream(
                     "/db/migration/V1__original_financial_schema.sql"))) {
            for (String sql : new String(source.readAllBytes(), StandardCharsets.UTF_8).split(";")) {
                if (!sql.isBlank()) statement.execute(sql);
            }
            statement.execute("INSERT INTO financial_transactions VALUES (RANDOM_UUID(), 'EXPENSE', 7.50,"
                    + " 'legacy synthetic', 'TEST', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)");
            statement.execute("INSERT INTO ai_interactions "
                    + "(channel,mode,input_text,response_text,status,created_at) VALUES "
                    + "('TEXT','demo','legacy input','legacy output','SUCCESS',CURRENT_TIMESTAMP)");

            var migration = Flyway.configure().dataSource(url, "sa", "").baselineOnMigrate(false)
                    .baselineVersion("1").cleanDisabled(true).load();
            assertThatThrownBy(migration::migrate).isInstanceOf(FlywayException.class);
            migration.baseline();
            migration.migrate();
            migration.validate();
            assertThat(migration.info().current().getVersion().getVersion()).isEqualTo("5");
            assertThat(migration.migrate().migrationsExecuted).isZero();
            try (var rows = statement.executeQuery("SELECT COUNT(*) FROM ai_interactions")) {
                rows.next();
                assertThat(rows.getLong(1)).isZero();
            }
            assertThatThrownBy(() -> statement.executeQuery("SELECT input_text FROM ai_interactions"))
                    .isInstanceOf(java.sql.SQLException.class);

            try (var rows = statement.executeQuery("SELECT description, owner_id FROM financial_transactions")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("legacy synthetic");
                assertThat(rows.getObject(2)).isNull();
                assertThat(rows.next()).isFalse();
            }
            try (var rows = statement.executeQuery("SELECT input_text, owner_id FROM ai_interactions_legacy")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("legacy input");
                assertThat(rows.getObject(2)).isNull();
                assertThat(rows.next()).isFalse();
            }
            try (var rows = statement.executeQuery("SELECT COUNT(*) FROM auth_principals")) {
                rows.next();
                assertThat(rows.getLong(1)).isZero();
            }
        }
    }
}
