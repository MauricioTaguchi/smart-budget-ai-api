package com.mauriciotaguchi.smartbudget.domain.model;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

public final class FinancialTransaction {

    private static final BigDecimal ONE_CENT = new BigDecimal("0.01");
    // HALF_UP rounds this first overflowing half-cent beyond NUMERIC(19, 2).
    private static final BigDecimal OVERFLOW = BigDecimal.TEN.pow(17).subtract(new BigDecimal("0.005"));

    private final UUID id;
    private final TransactionType type;
    private final BigDecimal amount;
    private final String description;
    private final String category;
    private final LocalDateTime occurredAt;
    private final LocalDateTime createdAt;

    public FinancialTransaction(
            UUID id,
            TransactionType type,
            BigDecimal amount,
            String description,
            String category,
            LocalDateTime occurredAt,
            LocalDateTime createdAt
    ) {
        this.id = Objects.requireNonNull(id, "O identificador é obrigatório.");
        this.type = Objects.requireNonNull(type, "O tipo é obrigatório.");

        if (amount == null || amount.compareTo(ONE_CENT) < 0) {
            throw new IllegalArgumentException("O valor mínimo é R$ 0,01.");
        }
        if (amount.compareTo(OVERFLOW) >= 0) {
            throw new IllegalArgumentException("O valor arredondado deve ter até 17 dígitos antes dos centavos.");
        }

        if (description == null || description.isBlank()) {
            throw new IllegalArgumentException("A descrição é obrigatória.");
        }

        this.amount = amount.setScale(2, RoundingMode.HALF_UP);
        this.description = description.trim();
        this.category = normalizeCategory(category);
        if (this.description.length() > 200) {
            throw new IllegalArgumentException("Use até 200 caracteres na descrição.");
        }
        this.createdAt = createdAt == null ? utcNow() : createdAt;
        this.occurredAt = occurredAt == null ? this.createdAt : occurredAt;
    }

    /** Use the same limit after case conversion for previews and persisted entries. */
    public static String normalizeCategory(String category) {
        if (category == null || category.isBlank()) {
            throw new IllegalArgumentException("A categoria é obrigatória.");
        }
        String normalized = category.trim().toUpperCase(Locale.ROOT);
        if (normalized.length() > 80) {
            throw new IllegalArgumentException("Use até 80 caracteres na categoria.");
        }
        return normalized;
    }

    // Only new entries use this stricter rule. Earlier records must remain readable.
    private static void validateNewText(String text) {
        if (text != null && (text.codePoints().anyMatch(Character::isISOControl)
                || text.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c)
                        || Character.getType(c) == Character.FORMAT))) {
            throw new IllegalArgumentException("Descrição e categoria devem conter texto válido.");
        }
    }

    // Match the precision of TIMESTAMP(6) in the receipt and the ledger.
    private static LocalDateTime utcNow() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    }

    public static FinancialTransaction create(
            TransactionType type,
            BigDecimal amount,
            String description,
            String category
    ) {
        validateNewText(description);
        validateNewText(category);
        LocalDateTime now = utcNow();
        return new FinancialTransaction(
                UUID.randomUUID(),
                type,
                amount,
                description,
                category,
                now,
                now
        );
    }

    public UUID getId() {
        return id;
    }

    public TransactionType getType() {
        return type;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public String getDescription() {
        return description;
    }

    public String getCategory() {
        return category;
    }

    public LocalDateTime getOccurredAt() {
        return occurredAt;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }
}
