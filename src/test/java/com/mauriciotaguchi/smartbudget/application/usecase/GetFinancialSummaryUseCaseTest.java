package com.mauriciotaguchi.smartbudget.application.usecase;

import com.mauriciotaguchi.smartbudget.application.dto.CreateTransactionCommand;
import com.mauriciotaguchi.smartbudget.application.dto.FinancialSummary;
import com.mauriciotaguchi.smartbudget.domain.model.TransactionType;
import com.mauriciotaguchi.smartbudget.domain.repository.TransactionRepository;
import com.mauriciotaguchi.smartbudget.domain.repository.TransactionTotal;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class GetFinancialSummaryUseCaseTest {
    private final java.util.UUID ownerId = java.util.UUID.randomUUID();

    @Test
    void summaryReadsOnlyAggregatesAndPreservesCountsLargerThanAnInteger() {
        TransactionRepository repository = mock(TransactionRepository.class);
        when(repository.totalsByOwnerId(ownerId)).thenReturn(List.of(
                new TransactionTotal(TransactionType.EXPENSE, new BigDecimal("21474836.48"), 2147483648L)));

        var summary = new GetFinancialSummaryUseCase(repository).execute(ownerId);

        assertEquals(2147483648L, summary.transactionCount());
        assertEquals(new BigDecimal("-21474836.48"), summary.balance());
        verify(repository).totalsByOwnerId(ownerId);
        verifyNoMoreInteractions(repository);
    }

    @Test
    void shouldCalculateIncomeExpenseAndBalance() {
        InMemoryTransactionRepository repository = new InMemoryTransactionRepository();
        CreateTransactionUseCase create = new CreateTransactionUseCase(repository);
        GetFinancialSummaryUseCase summaryUseCase =
                new GetFinancialSummaryUseCase(repository);

        create.execute(ownerId, new CreateTransactionCommand(
                TransactionType.INCOME,
                new BigDecimal("3000.00"),
                "Salário",
                "Trabalho"
        ));

        create.execute(ownerId, new CreateTransactionCommand(
                TransactionType.EXPENSE,
                new BigDecimal("500.00"),
                "Aluguel",
                "Moradia"
        ));

        FinancialSummary summary = summaryUseCase.execute(ownerId);

        assertEquals(new BigDecimal("3000.00"), summary.totalIncome());
        assertEquals(new BigDecimal("500.00"), summary.totalExpense());
        assertEquals(new BigDecimal("2500.00"), summary.balance());
        assertEquals(2, summary.transactionCount());
    }
}
