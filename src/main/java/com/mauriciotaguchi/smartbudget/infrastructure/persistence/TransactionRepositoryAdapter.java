package com.mauriciotaguchi.smartbudget.infrastructure.persistence;

import com.mauriciotaguchi.smartbudget.domain.model.FinancialTransaction;
import com.mauriciotaguchi.smartbudget.domain.model.TransactionType;
import com.mauriciotaguchi.smartbudget.domain.repository.TransactionRepository;
import com.mauriciotaguchi.smartbudget.domain.repository.TransactionTotal;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class TransactionRepositoryAdapter implements TransactionRepository {

    private final SpringDataTransactionJpaRepository repository;

    public TransactionRepositoryAdapter(SpringDataTransactionJpaRepository repository) {
        this.repository = repository;
    }

    @Override
    public FinancialTransaction save(UUID ownerId, FinancialTransaction transaction) {
        return repository.save(TransactionJpaEntity.fromDomain(ownerId, transaction)).toDomain();
    }

    @Override
    public StatementPage findPageByOwnerId(UUID ownerId, int page, int size) {
        java.util.Objects.requireNonNull(ownerId, "Proprietário obrigatório.");
        var slice = repository.findByOwnerIdOrderByOccurredAtDescIdDesc(ownerId, PageRequest.of(page, size));
        return new StatementPage(slice.stream().map(TransactionJpaEntity::toDomain).toList(), slice.hasNext());
    }

    @Override
    public StatementPage findExpensePageByOwnerId(UUID ownerId, int page, int size) {
        java.util.Objects.requireNonNull(ownerId, "Proprietário obrigatório.");
        var slice = repository.findByOwnerIdAndTypeOrderByOccurredAtDescIdDesc(
                ownerId, TransactionType.EXPENSE, PageRequest.of(page, size));
        return new StatementPage(slice.stream().map(TransactionJpaEntity::toDomain).toList(), slice.hasNext());
    }

    @Override
    public BigDecimal sumExpensesByOwnerId(UUID ownerId, LocalDateTime startInclusive, LocalDateTime endExclusive) {
        java.util.Objects.requireNonNull(ownerId, "Proprietário obrigatório.");
        return repository.sumByOwnerAndPeriod(ownerId, TransactionType.EXPENSE, startInclusive, endExclusive)
                .orElse(BigDecimal.ZERO);
    }

    @Override
    public List<TransactionTotal> totalsByOwnerId(UUID ownerId) {
        java.util.Objects.requireNonNull(ownerId, "Proprietário obrigatório.");
        return repository.totalsByOwnerId(ownerId);
    }

    @Override
    public Optional<FinancialTransaction> findByIdAndOwnerId(UUID id, UUID ownerId) {
        java.util.Objects.requireNonNull(ownerId, "Proprietário obrigatório.");
        return repository.findByIdAndOwnerId(id, ownerId).map(TransactionJpaEntity::toDomain);
    }

    @Override
    public int deleteByIdAndOwnerId(UUID id, UUID ownerId) {
        java.util.Objects.requireNonNull(ownerId, "Proprietário obrigatório.");
        return repository.deleteOwned(id, ownerId);
    }
}
