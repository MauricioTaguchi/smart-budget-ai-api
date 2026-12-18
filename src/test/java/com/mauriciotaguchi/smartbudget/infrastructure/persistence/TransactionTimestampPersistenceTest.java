package com.mauriciotaguchi.smartbudget.infrastructure.persistence;

import com.mauriciotaguchi.smartbudget.domain.model.FinancialTransaction;
import com.mauriciotaguchi.smartbudget.domain.model.TransactionType;
import org.flywaydb.core.Flyway;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.math.BigDecimal;
import java.sql.DriverManager;
import java.time.LocalDateTime;
import java.util.TimeZone;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hibernate.cfg.AvailableSettings.JAKARTA_NON_JTA_DATASOURCE;

class TransactionTimestampPersistenceTest {
    @Test
    @ResourceLock(Resources.TIME_ZONE)
    void replayPreservesUtcTimestampsDuringTheBerlinDaylightSavingGap() throws Exception {
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"));
            // 02:30 exists in UTC but the local clock in Berlin jumps from 01:59 to 03:00.
            LocalDateTime utc = LocalDateTime.parse("2026-03-29T02:30:00");
            var entry = new FinancialTransaction(UUID.randomUUID(), TransactionType.EXPENSE, BigDecimal.TEN,
                    "Test", "TEST", utc, utc);
            UUID owner = UUID.randomUUID();
            try (var connection = DriverManager.getConnection("jdbc:h2:mem:utc_" + owner, "sa", "")) {
                var dataSource = new SingleConnectionDataSource(connection, true);
                Flyway.configure().dataSource(dataSource).load().migrate();
                new JdbcTemplate(dataSource).update("""
                        INSERT INTO auth_principals (id, username, role, active, created_at)
                        VALUES (?, 'test', 'USER', FALSE, CURRENT_TIMESTAMP)
                        """, owner);

                var mapping = new Configuration().addAnnotatedClass(TransactionJpaEntity.class);
                mapping.getProperties().put(JAKARTA_NON_JTA_DATASOURCE, dataSource);
                try (var sessions = mapping.buildSessionFactory()) {
                    sessions.inTransaction(session -> session.persist(TransactionJpaEntity.fromDomain(owner, entry)));
                    // A separate session forces the same database read as an idempotent replay.
                    var loaded = sessions.fromTransaction(session ->
                            session.find(TransactionJpaEntity.class, entry.getId()).toDomain());
                    assertThat(loaded).extracting(FinancialTransaction::getOccurredAt, FinancialTransaction::getCreatedAt)
                            .containsExactly(utc, utc);
                }
            }
        } finally {
            TimeZone.setDefault(original);
        }
    }
}
