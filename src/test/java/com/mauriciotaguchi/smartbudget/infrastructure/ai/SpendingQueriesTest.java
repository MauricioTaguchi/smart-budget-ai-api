package com.mauriciotaguchi.smartbudget.infrastructure.ai;

import com.mauriciotaguchi.smartbudget.application.usecase.GetFinancialSummaryUseCase;
import com.mauriciotaguchi.smartbudget.application.usecase.ListTransactionsUseCase;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class SpendingQueriesTest {
    private final UUID owner = UUID.randomUUID();
    private final ListTransactionsUseCase list = mock(ListTransactionsUseCase.class);
    private final GetFinancialSummaryUseCase summary = mock(GetFinancialSummaryUseCase.class);
    private final AiCommandPolicy policy = new AiCommandPolicy();
    // It is still February in São Paulo. Periods are always resolved in UTC.
    private final Clock clock = Clock.fixed(Instant.parse("2024-03-01T00:00:00Z"), ZoneId.of("America/Sao_Paulo"));
    private final LocalFinancialQueries queries = new LocalFinancialQueries(list, summary, clock);

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "hoje             | 2024-03-01 | 2024-03-02 | 01/03/2024",
            "ontem            | 2024-02-29 | 2024-03-01 | 29/02/2024",
            "neste mês        | 2024-03-01 | 2024-04-01 | 01/03/2024 a 31/03/2024",
            "no mês passado   | 2024-02-01 | 2024-03-01 | 01/02/2024 a 29/02/2024",
            "em 2023-12       | 2023-12-01 | 2024-01-01 | 01/12/2023 a 31/12/2023",
            "em 12/2023       | 2023-12-01 | 2024-01-01 | 01/12/2023 a 31/12/2023",
            "no dia 31/12/2023| 2023-12-31 | 2024-01-01 | 31/12/2023",
            "em 2024-02-29    | 2024-02-29 | 2024-03-01 | 29/02/2024"
    })
    void periodUsesHalfOpenUtcDates(String period, LocalDate start, LocalDate end, String label) {
        when(summary.expenses(owner, start, end)).thenReturn(new BigDecimal("123.40"));
        String answer = queries.answer(owner, "Quanto eu gastei " + period + "?", policy);
        assertThat(answer).contains(label, "UTC", "R$ 123.40");
        verify(summary).expenses(owner, start, end);
        verifyNoMoreInteractions(list, summary);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Quanto gastei em 29/02/2025?", "Quanto gastei em 2024-15?", "Quanto gastei no dia 04/2024?",
            "Quanto gastei nos últimos 30 dias?", "Quanto gastei ontem e hoje?", "Quanto gastei com café?",
            "Quanto gastei na categoria SALDO?", "Quanto gastei hoje em reais na categoria TESTE?",
            "Extrato de ontem", "Qual meu saldo em 01/01/2024?", "Liste as despesas de maio",
            "Gastos recentes página 0", "Últimos gastos página 999999999", "Resumo semanal"
    })
    void unsupportedQualifiersNeverFallBackToAnUnfilteredRead(String message) {
        assertThat(queries.answer(owner, message, policy)).contains("filtro ou período")
                .doesNotContain("R$", "todo o histórico");
        verifyNoInteractions(list, summary);
    }
}
