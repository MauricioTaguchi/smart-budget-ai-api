package com.mauriciotaguchi.smartbudget.domain.repository;

import com.mauriciotaguchi.smartbudget.domain.model.FinancialTransaction;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface TransactionRepository {

    FinancialTransaction save(UUID ownerId, FinancialTransaction transaction);

    StatementPage findPageByOwnerId(UUID ownerId, int page, int size);

    StatementPage findExpensePageByOwnerId(UUID ownerId, int page, int size);

    BigDecimal sumExpensesByOwnerId(UUID ownerId, LocalDateTime startInclusive, LocalDateTime endExclusive);

    List<TransactionTotal> totalsByOwnerId(UUID ownerId);

    record StatementPage(List<FinancialTransaction> items, boolean hasNext) {}

    Optional<FinancialTransaction> findByIdAndOwnerId(UUID id, UUID ownerId);

    int deleteByIdAndOwnerId(UUID id, UUID ownerId);
}
