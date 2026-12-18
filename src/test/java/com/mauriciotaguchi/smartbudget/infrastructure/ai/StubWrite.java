package com.mauriciotaguchi.smartbudget.infrastructure.ai;

import com.mauriciotaguchi.smartbudget.application.dto.TransactionView;
import com.mauriciotaguchi.smartbudget.infrastructure.idempotency.FinancialWrite;

import java.util.UUID;
import java.util.function.Supplier;

/** Synchronous test substitute for the transaction around mocked use cases. */
enum StubWrite implements FinancialWrite {
    DIRECT;

    @Override public TransactionView create(Supplier<TransactionView> action) { return action.get(); }
    @Override public void delete(UUID id, Runnable action) { action.run(); }
}
