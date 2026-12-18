package com.mauriciotaguchi.smartbudget.infrastructure.ai;

import com.mauriciotaguchi.smartbudget.application.dto.TransactionView;
import com.mauriciotaguchi.smartbudget.application.usecase.CreateTransactionUseCase;
import com.mauriciotaguchi.smartbudget.application.usecase.GetFinancialSummaryUseCase;
import com.mauriciotaguchi.smartbudget.application.usecase.ListTransactionsUseCase;
import com.mauriciotaguchi.smartbudget.domain.model.TransactionType;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DemoFinancialAssistantTest {
    private final UUID owner = UUID.randomUUID();
    private final CreateTransactionUseCase create = mock(CreateTransactionUseCase.class);
    private final DemoFinancialAssistant assistant = new DemoFinancialAssistant(create,
            mock(ListTransactionsUseCase.class), mock(GetFinancialSummaryUseCase.class),
            mock(AiAuditService.class), new AiCommandPolicy());

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "89.90 | 89.90", "89,90 | 89.90", "R$1.200 | 1200.00", "1.200,50 | 1200.50",
            "R$ 3.456.789,01 | 3456789.01", "2500 | 2500.00", "0,1 | 0.10", "0.01 | 0.01"
    })
    void savesTheEntireAmount(String input, BigDecimal expected) {
        when(create.execute(eq(owner), any())).thenReturn(new TransactionView(UUID.randomUUID(),
                TransactionType.EXPENSE, expected, "Café", "ALIMENTACAO", LocalDateTime.now()));
        assistant.processText(owner, "Confirmo: registrar despesa de " + input + " com café", StubWrite.DIRECT);
        verify(create).execute(eq(owner), argThat(c -> c.amount().equals(expected)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "CONFIRMAR ganho de 1.200 | 1200.00",
            "Confirmar receita de 125 com reembolso de gastos | 125.00",
            "Confirmo: registrar uma receita de R$ 89,90. | 89.90",
            "Confirmar receita de 1.200,50. | 1200.50"
    })
    void explicitIncomeTypeTakesPrecedenceOverTheDescription(String message, BigDecimal expected) {
        when(create.execute(eq(owner), any())).thenReturn(new TransactionView(UUID.randomUUID(),
                TransactionType.INCOME, expected, "Reembolso", "OUTROS", LocalDateTime.now()));
        assistant.processText(owner, message, StubWrite.DIRECT);
        verify(create).execute(eq(owner), argThat(c ->
                c.type() == TransactionType.INCOME && c.amount().equals(expected)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Ganho de 1.200", "Receita de 125 com reembolso de gastos",
            "Não confirmar ganho de 1.200", "Confirmar receita de 89,90?"})
    void incomePreviewsUseTheFirstWholeTypeWordWithoutSaving(String command) {
        assertThat(assistant.processText(owner, command, StubWrite.DIRECT).answer()).contains("Confirme antes de salvar: receita");
        verifyNoInteractions(create);
    }

    @ParameterizedTest
    @ValueSource(strings = {"89,90..", "89,90. com mercado", "89,999", "1,200.50", "2.34,50", "1.2.3", "22..10", "0,00", "-2", "0.001",
            "1.200,501", "30 e 40", "30 e (40)", "35/90", "50abc", "100000000000000000", "R$ 9,0,0"})
    void rejectsAmbiguousOrInvalidAmounts(String input) {
        assertThatThrownBy(() -> assistant.processText(owner, "CONFIRMAR despesa de " + input, StubWrite.DIRECT))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(create);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Não confirmar despesa de 89,90", "Registrar despesa de 89,90 sem confirmar",
            "Confirmaria despesa de 89,90", "Confirmar despesa de 89,90?",
            "Confirmo que não quero registrar despesa de 89,90", "Confirmar despesa de 89,90 ou receita",
            "CONFIRMAR despesa de 89,90 não efetuar", "Confirmar se houve uma despesa de 89,90",
            "Confirmar excluir despesa de 89,90", "Confirmo despesa de 89,90 talvez"
    })
    void uncertainRequestsCanOnlyGenerateAPreview(String command) {
        assertThat(assistant.processText(owner, command, StubWrite.DIRECT).answer()).contains("Confirme antes de salvar");
        verifyNoInteractions(create);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Confirmar receita de 3 mil reais", "Confirmar despesa de 90 centavos",
            "Confirmar despesa de 10 dólares", "Despesa de 30 libras"})
    void ambiguousUnitsAreNotPresentedAsAnAmountInReais(String message) {
        assertThat(assistant.processText(owner, message, StubWrite.DIRECT).answer())
                .contains("Nenhum lançamento foi feito").doesNotContain("R$");
        verifyNoInteractions(create);
    }
}
