package com.mauriciotaguchi.smartbudget.domain.model;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FinancialTransactionTextTest {

    @ParameterizedTest
    @ValueSource(strings = {"\u00a0", "\u202f", "\u2007", "\u0085", " \t\u00a0\u3000\n",
            "\0texto", "tex\0to", "texto\0", "x\ny", "\u200b\u2060"})
    void creationRejectsControlCharactersAndInvisibleLabels(String invalid) {
        assertThatThrownBy(() -> FinancialTransaction.create(TransactionType.EXPENSE, BigDecimal.ONE, invalid, "A"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FinancialTransaction.create(TransactionType.EXPENSE, BigDecimal.ONE, "A", invalid))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void validTextMayContainSpacingAndAnUppercaseCategoryMayReachTheExactLimit() {
        var saved = FinancialTransaction.create(TransactionType.EXPENSE, BigDecimal.ONE,
                " Café\u00a0da manhã ", " " + "ß".repeat(40) + " ");
        assertThat(saved.getDescription()).isEqualTo("Café\u00a0da manhã");
        assertThat(saved.getCategory()).isEqualTo("S".repeat(80));
    }

    @Test
    void reconstructionStillAcceptsLegacyContent() {
        var now = LocalDateTime.of(2024, 1, 1, 0, 0);
        var legacy = new FinancialTransaction(UUID.randomUUID(), TransactionType.EXPENSE, BigDecimal.ONE,
                "\u00a0", "A\0B", now, now);
        assertThat(legacy.getDescription()).isEqualTo("\u00a0");
        assertThat(legacy.getCategory()).isEqualTo("A\0B");
    }
}
