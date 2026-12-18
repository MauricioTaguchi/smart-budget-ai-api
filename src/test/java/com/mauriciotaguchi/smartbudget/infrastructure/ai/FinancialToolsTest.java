package com.mauriciotaguchi.smartbudget.infrastructure.ai;

import com.mauriciotaguchi.smartbudget.application.usecase.CreateTransactionUseCase;
import com.mauriciotaguchi.smartbudget.application.usecase.DeleteTransactionUseCase;
import com.mauriciotaguchi.smartbudget.application.usecase.GetFinancialSummaryUseCase;
import com.mauriciotaguchi.smartbudget.application.usecase.ListTransactionsUseCase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verify;

class FinancialToolsTest {

    private final CreateTransactionUseCase create = mock(CreateTransactionUseCase.class);
    private final DeleteTransactionUseCase delete = mock(DeleteTransactionUseCase.class);
    private final FinancialToolsFactory factory = new FinancialToolsFactory(
            create, mock(ListTransactionsUseCase.class), mock(GetFinancialSummaryUseCase.class), delete);
    private final UUID owner = UUID.randomUUID();
    private final UUID transaction = UUID.randomUUID();

    private FinancialTools forMessage(String message) {
        return factory.forOwner(owner, new AiCommandPolicy().confirmation(message));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Confirmar despesa de\u00a089,90 em 2 parcelas",
            "Confirmar despesa de 2 mil reais",
            "Confirmar despesa de 2 centavos",
            "Confirmar despesa de 2 caso seja aprovada",
            "Confirmar despesa de 2 mas desisti"
    })
    void ambiguousTextCannotAuthorizeAToolEvenIfTheModelConfirms(String message) {
        FinancialTools tools = forMessage(message);
        assertThatThrownBy(() -> tools.registerTransaction(
                "EXPENSE", new BigDecimal("2.00"), "Café", "ALIMENTACAO", true
        )).hasMessageContaining("confirmação explícita");
        verifyNoInteractions(create, delete);
    }

    @Test
    void refusesMutationWithoutConfirmation() {
        FinancialTools tools = forMessage("Confirmar despesa de 10");
        assertThatThrownBy(() -> tools.registerTransaction(
                "EXPENSE", BigDecimal.TEN, "Café", "ALIMENTACAO", false
        )).hasMessageContaining("confirmação explícita");

        assertThatThrownBy(() -> forMessage("Confirmar excluir " + transaction)
                .deleteFinancialTransaction(transaction.toString(), false))
                .hasMessageContaining("confirmação explícita");

        verifyNoInteractions(create, delete);
    }

    @Test
    void modelCannotAuthorizeAWritingToolOnItsOwn() {
        FinancialTools tools = forMessage("Não confirmar despesa de 10");
        assertThatThrownBy(() -> tools.registerTransaction(
                "EXPENSE", BigDecimal.TEN, "Café", "ALIMENTACAO", true
        )).hasMessageContaining("confirmação explícita");
        assertThatThrownBy(() -> tools.deleteFinancialTransaction(transaction.toString(), true))
                .hasMessageContaining("confirmação explícita");
        verifyNoInteractions(create, delete);
    }

    @Test
    void creationCannotChangeTheConfirmedTypeAmountOrAction() {
        FinancialTools tools = forMessage("Confirmar despesa de 10");
        assertThatThrownBy(() -> tools.registerTransaction(
                "INCOME", BigDecimal.TEN, "Café", "ALIMENTACAO", true
        )).hasMessageContaining("confirmação explícita");
        assertThatThrownBy(() -> tools.registerTransaction(
                "EXPENSE", BigDecimal.ONE, "Café", "ALIMENTACAO", true
        )).hasMessageContaining("confirmação explícita");
        assertThatThrownBy(() -> tools.deleteFinancialTransaction(transaction.toString(), true))
                .hasMessageContaining("confirmação explícita");
        verifyNoInteractions(create, delete);
    }

    @Test
    void deletionMustReferToTheExactConfirmedTransaction() {
        FinancialTools tools = forMessage("Confirmar excluir " + transaction);
        assertThatThrownBy(() -> tools.deleteFinancialTransaction(UUID.randomUUID().toString(), true))
                .hasMessageContaining("confirmação explícita");
        verifyNoInteractions(delete);
        tools.deleteFinancialTransaction(transaction.toString(), true);
        assertThatThrownBy(() -> tools.deleteFinancialTransaction(transaction.toString(), true))
                .hasMessageContaining("já foi usado");
        verify(delete).execute(owner, transaction);
    }
}
