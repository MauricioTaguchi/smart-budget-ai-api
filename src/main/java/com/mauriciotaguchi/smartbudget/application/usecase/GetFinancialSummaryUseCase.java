package com.mauriciotaguchi.smartbudget.application.usecase;

import com.mauriciotaguchi.smartbudget.application.dto.FinancialSummary;
import com.mauriciotaguchi.smartbudget.domain.repository.TransactionRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;
import java.util.Objects;

@Service
public class GetFinancialSummaryUseCase {

    private final TransactionRepository repository;

    public GetFinancialSummaryUseCase(TransactionRepository repository) {
        this.repository = repository;
    }

    @Transactional(readOnly = true)
    public BigDecimal expenses(UUID ownerId, LocalDate startInclusive, LocalDate endExclusive) {
        Objects.requireNonNull(ownerId, "Proprietário obrigatório.");
        if (!startInclusive.isBefore(endExclusive)) throw new IllegalArgumentException("Período inválido.");
        return repository.sumExpensesByOwnerId(ownerId, startInclusive.atStartOfDay(), endExclusive.atStartOfDay());
    }

    @Transactional(readOnly = true)
    public FinancialSummary execute(UUID ownerId) {
        Objects.requireNonNull(ownerId, "Proprietário obrigatório.");
        BigDecimal income = BigDecimal.ZERO;
        BigDecimal expense = BigDecimal.ZERO;
        long count = 0;
        for (var total : repository.totalsByOwnerId(ownerId)) {
            switch (total.type()) {
                case INCOME -> income = total.amount();
                case EXPENSE -> expense = total.amount();
            }
            count += total.count();
        }
        return new FinancialSummary(income, expense, income.subtract(expense), count);
    }
}
