package com.mauriciotaguchi.smartbudget.infrastructure.ai;

import com.mauriciotaguchi.smartbudget.application.usecase.CreateTransactionUseCase;
import com.mauriciotaguchi.smartbudget.application.usecase.DeleteTransactionUseCase;
import com.mauriciotaguchi.smartbudget.application.usecase.GetFinancialSummaryUseCase;
import com.mauriciotaguchi.smartbudget.application.usecase.ListTransactionsUseCase;
import com.mauriciotaguchi.smartbudget.infrastructure.idempotency.FinancialWrite;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
public class FinancialToolsFactory {
    private final CreateTransactionUseCase create;
    private final LocalFinancialQueries queries;
    private final DeleteTransactionUseCase delete;

    public FinancialToolsFactory(CreateTransactionUseCase create, ListTransactionsUseCase list,
                                 GetFinancialSummaryUseCase summary, DeleteTransactionUseCase delete) {
        this.create = create;
        this.queries = new LocalFinancialQueries(list, summary);
        this.delete = delete;
    }

    String localAnswer(UUID trustedOwnerId, String message, AiCommandPolicy policy) {
        return queries.answer(trustedOwnerId, message, policy);
    }

    public FinancialTools forOwner(UUID trustedOwnerId, AiCommandPolicy.Confirmation confirmation) {
        return forOwner(trustedOwnerId, confirmation, FinancialWrite.UNKEYED);
    }

    public FinancialTools forOwner(UUID trustedOwnerId, AiCommandPolicy.Confirmation confirmation, FinancialWrite write) {
        return new FinancialTools(trustedOwnerId, confirmation, create, delete, write);
    }
}
