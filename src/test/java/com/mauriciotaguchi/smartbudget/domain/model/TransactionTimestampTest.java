package com.mauriciotaguchi.smartbudget.domain.model;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;

class TransactionTimestampTest {
    @Test
    @ResourceLock(Resources.TIME_ZONE)
    void newEntriesUseUtcEvenWhenTheHostRunsInAnotherZone() {
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"));
            var before = LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1);
            var transaction = FinancialTransaction.create(TransactionType.INCOME, BigDecimal.ONE, "A", "B");
            assertThat(transaction.getOccurredAt()).isBetween(before, LocalDateTime.now(ZoneOffset.UTC));
            assertThat(transaction.getCreatedAt()).isEqualTo(transaction.getOccurredAt());
        } finally {
            TimeZone.setDefault(original);
        }
    }
}
