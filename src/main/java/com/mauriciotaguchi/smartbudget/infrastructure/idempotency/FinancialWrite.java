package com.mauriciotaguchi.smartbudget.infrastructure.idempotency;

import com.mauriciotaguchi.smartbudget.application.dto.TransactionView;

import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/** Request-bound, including when an assistant tool runs on a different thread. */
public interface FinancialWrite {
    // For standalone domain calls only. Every HTTP operation uses FinancialIdempotency.bind
    // or voice, even without an Idempotency-Key, to recheck its original credential.
    FinancialWrite UNKEYED = new FinancialWrite() {};

    default TransactionView create(Supplier<TransactionView> action) {
        return action.get();
    }

    default void delete(UUID id, Runnable action) {
        action.run();
    }

    /** An assistant retry can skip the provider. The mutation still rechecks under a lock. */
    default Optional<String> previousAnswer() {
        return Optional.empty();
    }
}
