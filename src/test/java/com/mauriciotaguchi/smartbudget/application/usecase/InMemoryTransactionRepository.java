package com.mauriciotaguchi.smartbudget.application.usecase;

import com.mauriciotaguchi.smartbudget.domain.model.FinancialTransaction;
import com.mauriciotaguchi.smartbudget.domain.model.TransactionType;
import com.mauriciotaguchi.smartbudget.domain.repository.TransactionRepository;
import com.mauriciotaguchi.smartbudget.domain.repository.TransactionTotal;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

class InMemoryTransactionRepository implements TransactionRepository {

    private final Map<UUID, List<FinancialTransaction>> byOwner = new HashMap<>();

    @Override
    public FinancialTransaction save(UUID ownerId, FinancialTransaction transaction) {
        var transactions = byOwner.computeIfAbsent(Objects.requireNonNull(ownerId), ignored -> new ArrayList<>());
        transactions.removeIf(item -> item.getId().equals(transaction.getId()));
        transactions.add(transaction);
        return transaction;
    }

    @Override
    public StatementPage findPageByOwnerId(UUID ownerId, int page, int size) {
        var rows = findAllByOwnerId(ownerId).stream()
                .sorted(Comparator.comparing(FinancialTransaction::getOccurredAt)
                        .thenComparing(row -> row.getId().toString()).reversed())
                .skip((long) page * size)
                .limit(size + 1L)
                .toList();
        return new StatementPage(rows.stream().limit(size).toList(), rows.size() > size);
    }

    @Override
    public List<TransactionTotal> totalsByOwnerId(UUID ownerId) {
        var totals = new ArrayList<TransactionTotal>();
        for (var type : TransactionType.values()) {
            var amounts = findAllByOwnerId(ownerId).stream()
                    .filter(row -> row.getType() == type)
                    .map(FinancialTransaction::getAmount).toList();
            if (!amounts.isEmpty()) {
                totals.add(new TransactionTotal(type, amounts.stream().reduce(BigDecimal.ZERO, BigDecimal::add),
                        amounts.size()));
            }
        }
        return totals;
    }

    List<FinancialTransaction> findAllByOwnerId(UUID ownerId) {
        return List.copyOf(byOwner.getOrDefault(Objects.requireNonNull(ownerId), List.of()));
    }

    @Override
    public Optional<FinancialTransaction> findByIdAndOwnerId(UUID id, UUID ownerId) {
        return findAllByOwnerId(ownerId).stream()
                .filter(item -> item.getId().equals(id))
                .findFirst();
    }

    @Override
    public int deleteByIdAndOwnerId(UUID id, UUID ownerId) {
        List<FinancialTransaction> rows = byOwner.get(Objects.requireNonNull(ownerId));
        return rows != null && rows.removeIf(item -> item.getId().equals(id)) ? 1 : 0;
    }
}
