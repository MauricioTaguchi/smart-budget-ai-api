package com.mauriciotaguchi.smartbudget.infrastructure.ai;

import com.mauriciotaguchi.smartbudget.application.dto.FinancialSummary;
import com.mauriciotaguchi.smartbudget.application.dto.TransactionView;
import com.mauriciotaguchi.smartbudget.application.usecase.CreateTransactionUseCase;
import com.mauriciotaguchi.smartbudget.application.usecase.DeleteTransactionUseCase;
import com.mauriciotaguchi.smartbudget.application.usecase.GetFinancialSummaryUseCase;
import com.mauriciotaguchi.smartbudget.application.usecase.ListTransactionsUseCase;
import com.mauriciotaguchi.smartbudget.domain.model.TransactionType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.audio.transcription.TranscriptionModel;
import org.springframework.ai.audio.tts.TextToSpeechModel;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.core.io.ByteArrayResource;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class OpenAiPrivacyTest {
    private final UUID owner = UUID.randomUUID();
    private final CreateTransactionUseCase create = mock(CreateTransactionUseCase.class);
    private final DeleteTransactionUseCase delete = mock(DeleteTransactionUseCase.class);
    private final ListTransactionsUseCase list = mock(ListTransactionsUseCase.class);
    private final GetFinancialSummaryUseCase summary = mock(GetFinancialSummaryUseCase.class);
    private final AiAuditService audit = mock(AiAuditService.class);
    private final ChatClient chat = mock(ChatClient.class);
    private final TranscriptionModel transcriber = mock(TranscriptionModel.class);
    private final TextToSpeechModel speech = mock(TextToSpeechModel.class);
    private final TransactionView transaction = new TransactionView(UUID.randomUUID(), TransactionType.EXPENSE,
            BigDecimal.TEN, "Descrição reservada", "PARTICULAR", LocalDateTime.now());
    private OpenAiFinancialAssistant assistant;

    @BeforeEach
    void setup() {
        var builder = mock(ChatClient.Builder.class);
        when(builder.defaultSystem(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(chat);
        var factory = new FinancialToolsFactory(create, list, summary, delete);
        assistant = new OpenAiFinancialAssistant(builder, factory, transcriber, speech, audit, new AiCommandPolicy());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Mostre meu extrato", "Liste minhas transações", "Quais os últimos lançamentos?"})
    void statementIsOnlyReturnedToTheAuthenticatedCaller(String query) {
        when(list.execute(owner, 0, 50)).thenReturn(new ListTransactionsUseCase.Page(List.of(transaction), false));
        var result = assistant.processText(owner, query, StubWrite.DIRECT);
        assertThat(result.answer()).contains(transaction.description());
        assertThat(result.mode()).isEqualTo("openai");
        verify(audit).success(owner, "TEXT");
        verifyNoInteractions(chat, transcriber, speech, summary, create, delete);
    }

    @Test
    void expenseSearchesStayLocalAndNeverInvokeAFinancialWrite() {
        when(list.expenses(owner, 0, 50)).thenReturn(new ListTransactionsUseCase.Page(List.of(transaction), false));
        when(summary.expenses(owner, LocalDate.of(2025, 12, 1), LocalDate.of(2026, 1, 1)))
                .thenReturn(BigDecimal.TEN);
        assertThat(assistant.processText(owner, "Quais foram os meus últimos gastos?", StubWrite.DIRECT).answer())
                .contains(transaction.description());
        assertThat(assistant.processText(owner, "Quanto gastei em 12/2025?", StubWrite.DIRECT).answer())
                .contains("R$ 10.00", "UTC");
        assertThat(assistant.processText(owner, "Quanto gastei no mercado?", StubWrite.DIRECT).answer())
                .contains("filtro ou período").doesNotContain("R$");
        verifyNoInteractions(chat, transcriber, speech, create, delete);
    }

    @Test
    void summaryPreviewsAndUnknownTextStayLocal() {
        when(summary.execute(owner)).thenReturn(new FinancialSummary(BigDecimal.ZERO, BigDecimal.TEN,
                BigDecimal.TEN.negate(), 1));
        assertThat(assistant.processText(owner, "Qual o saldo?", StubWrite.DIRECT).answer()).contains("saldo: R$ -10");
        assertThat(assistant.processText(owner, "Despesa de 20 na categoria PARTICULAR", StubWrite.DIRECT).answer())
                .contains("Confirme antes de salvar");
        assertThat(assistant.processText(owner, "Texto livre " + UUID.randomUUID(), StubWrite.DIRECT).answer()).contains("Não entendi");
        verifyNoInteractions(chat, transcriber, speech, list, create, delete);
    }

    @ParameterizedTest
    @ValueSource(strings = {"EXTRATO", "SALDO", "HISTÓRICO", "SALDO_2026", "EXTRATO-MENSAL"})
    void categoryNamesNeverTriggerFinancialReads(String category) {
        String message = "Despesa de 10 na categoria " + category;
        assertThat(assistant.processText(owner, message, StubWrite.DIRECT).answer())
                .contains("Confirme antes de salvar", "R$ 10.00", category);
        assertThat(assistant.processText(owner, message + " se eu decidir", StubWrite.DIRECT).answer())
                .contains("Nenhum lançamento foi feito");
        verifyNoInteractions(list, summary, create, delete, chat, transcriber, speech);
    }

    @Test
    void voiceAndTextPreviewsUseTheSameNormalizedCategoryAsTheLedger() {
        String command = "Despesa de 10 na categoria " + "ß".repeat(40);
        assertThat(assistant.processText(owner, command, StubWrite.DIRECT).answer()).contains("S".repeat(80));
        assertThat(VoicePreview.from(new AiCommandPolicy(), command).category()).isEqualTo("S".repeat(80));
        verifyNoInteractions(list, summary, create, delete, chat, transcriber, speech);
    }

    @Test
    void categoryMarkerUsesTheGrammarNormalizationWithoutRemovingValueAccents() {
        String prefix = "Despesa de 10 na categoría\u00a0";
        assertThat(assistant.processText(owner, prefix + "café.", StubWrite.DIRECT).answer()).contains("CAFÉ");
        assertThatThrownBy(() -> assistant.processText(owner, "Confirmo " + prefix + "ß".repeat(41), StubWrite.DIRECT))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("80");
        verifyNoInteractions(list, summary, create, delete, chat, transcriber, speech);
    }

    @Test
    void voiceQueryNeverSendsAStatementOrTranscriptToSpeechOrChat() {
        var audio = new ByteArrayResource(new byte[]{1});
        when(transcriber.transcribe(audio)).thenReturn("Extrato da conta particular");
        when(speech.call(anyString())).thenReturn(new byte[]{2});

        var result = assistant.processVoice(owner, audio, () -> false, true);

        assertThat(result.audio()).containsExactly(2);
        assertThat(result.preview().guidance()).contains("CONFIRMAR", "texto")
                .doesNotContain("particular");
        verify(speech).call(result.preview().guidance());
        verifyNoMoreInteractions(speech);
        verifyNoInteractions(chat, list, summary, create, delete);
    }

    @Test
    void previousVoiceReceiptsAreReadOnlyAndSkipTranscription() {
        var result = assistant.processVoice(owner, new ByteArrayResource(new byte[]{1}), () -> true, false);
        assertThat(result.preview().action()).isEqualTo(VoicePreview.Action.PREVIOUS);
        assertThat(result.preview().readOnly()).isTrue();
        assertThat(result.preview().transactionId()).isNull();
        verifyNoInteractions(chat, transcriber, speech, list, summary, create, delete);
    }

    @Test
    void anInterruptedProviderCannotRunALateWriteAfterFailure() {
        var prompt = mock(ChatClient.ChatClientRequestSpec.class);
        when(chat.prompt(anyString())).thenReturn(prompt);
        var pending = new AtomicReference<FinancialTools>();
        when(prompt.tools(any(FinancialTools.class))).thenAnswer(call -> {
            pending.set(call.getArgument(0));
            throw new IllegalStateException("synthetic disconnect");
        });

        assertThatThrownBy(() -> assistant.processText(owner, "Confirmar despesa de 10", StubWrite.DIRECT))
                .isInstanceOf(AiProviderUnavailableException.class);
        assertThatThrownBy(() -> pending.get().registerTransaction("EXPENSE", BigDecimal.TEN, true))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("já foi usado");
        verifyNoInteractions(create, delete);
    }

    @Test
    void registrationOnlySendsTypeAndAmountAndDiscardsProviderProse() {
        when(create.execute(eq(owner), any())).thenReturn(transaction);
        var prompt = mock(ChatClient.ChatClientRequestSpec.class);
        var response = mock(ChatClient.CallResponseSpec.class);
        when(chat.prompt(anyString())).thenReturn(prompt);
        when(prompt.tools(any(FinancialTools.class))).thenAnswer(call -> {
            FinancialTools tools = call.getArgument(0);
            assertThat(tools.registerTransaction("EXPENSE", BigDecimal.TEN, true))
                    .isEqualTo("Transação registrada com sucesso.");
            return prompt;
        });
        when(prompt.call()).thenReturn(response);
        when(response.content()).thenReturn("Texto externo");

        var result = assistant.processText(owner, "Confirmar despesa de R$ 10,00 com café na categoria PARTICULAR", StubWrite.DIRECT);

        assertThat(result.answer()).isEqualTo("Transação registrada com sucesso.");
        verify(chat).prompt("CONFIRMAR EXPENSE 10.00");
        verifyNoMoreInteractions(chat);
        verify(create).execute(eq(owner), argThat(command -> command.category().equals("PARTICULAR")));
        verifyNoInteractions(list, summary, delete);
    }

    @Test
    void callbackDoesNotForwardAnExceptionWithPrivateDetails() {
        when(create.execute(eq(owner), any())).thenThrow(new IllegalStateException(transaction.description()));
        var policy = new AiCommandPolicy();
        var tools = new FinancialToolsFactory(create, list, summary, delete)
                .forOwner(owner, policy.confirmation("Confirmar despesa de 10"), StubWrite.DIRECT);
        assertThatThrownBy(() -> tools.registerTransaction("EXPENSE", BigDecimal.TEN, true))
                .hasMessage("Não foi possível concluir a operação.").hasNoCause();
    }

    @Test
    void providerProseAloneCannotGenerateASuccessReceipt() {
        var prompt = mock(ChatClient.ChatClientRequestSpec.class);
        var response = mock(ChatClient.CallResponseSpec.class);
        when(chat.prompt(anyString())).thenReturn(prompt);
        when(prompt.tools(any(FinancialTools.class))).thenReturn(prompt);
        when(prompt.call()).thenReturn(response);
        when(response.content()).thenReturn("Transação registrada com sucesso.");

        assertThatThrownBy(() -> assistant.processText(owner, "Confirmar despesa de 10", StubWrite.DIRECT))
                .isInstanceOf(AiProviderUnavailableException.class);
        verify(audit).failure(owner, "TEXT");
        verifyNoInteractions(create, delete);
    }
}
