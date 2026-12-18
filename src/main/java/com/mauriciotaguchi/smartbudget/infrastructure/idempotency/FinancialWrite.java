package com.mauriciotaguchi.smartbudget.infrastructure.idempotency;

import com.mauriciotaguchi.smartbudget.application.dto.TransactionView;

import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/** Request-bound, including when an assistant tool runs on a different thread. */
public interface FinancialWrite {
    TransactionView create(Supplier<TransactionView> action);

    void delete(UUID id, Runnable action);

    /** Format an already committed result without a second database call. */
    default String creationAnswer(TransactionView saved) {
        return "Transação registrada com sucesso.";
    }

    /** An assistant retry can skip the provider. The mutation still rechecks under a lock. */
    default Optional<String> previousAnswer() {
        return Optional.empty();
    }
}
