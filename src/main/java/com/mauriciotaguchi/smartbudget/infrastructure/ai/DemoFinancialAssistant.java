package com.mauriciotaguchi.smartbudget.infrastructure.ai;

import com.mauriciotaguchi.smartbudget.application.dto.TransactionView;
import com.mauriciotaguchi.smartbudget.application.usecase.CreateTransactionUseCase;
import com.mauriciotaguchi.smartbudget.application.usecase.GetFinancialSummaryUseCase;
import com.mauriciotaguchi.smartbudget.application.usecase.ListTransactionsUseCase;
import com.mauriciotaguchi.smartbudget.domain.model.TransactionType;
import com.mauriciotaguchi.smartbudget.infrastructure.idempotency.FinancialWrite;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

import java.util.UUID;
import java.util.Objects;

@Service
@Profile("!openai")
public class DemoFinancialAssistant implements FinancialAssistant {

    private final CreateTransactionUseCase createTransaction;
    private final LocalFinancialQueries queries;
    private final AiAuditService auditService;
    private final AiCommandPolicy commandPolicy;

    public DemoFinancialAssistant(
            CreateTransactionUseCase createTransaction,
            ListTransactionsUseCase listTransactions,
            GetFinancialSummaryUseCase getSummary,
            AiAuditService auditService,
            AiCommandPolicy commandPolicy
    ) {
        this.createTransaction = createTransaction;
        this.queries = new LocalFinancialQueries(listTransactions, getSummary);
        this.auditService = auditService;
        this.commandPolicy = commandPolicy;
    }

    @Override
    public AssistantTextResult processText(UUID ownerId, String message, FinancialWrite write) {
        Objects.requireNonNull(ownerId, "Proprietário obrigatório.");
        try {
            String answer = write.previousAnswer().orElseGet(() -> interpret(ownerId, message, write));
            auditService.success(ownerId, "TEXT");
            return new AssistantTextResult(message, answer, "demo");
        } catch (RuntimeException exception) {
            auditService.failure(ownerId, "TEXT");
            throw exception;
        }
    }

    @Override
    public AssistantVoiceResult processVoice(UUID ownerId, Resource audio, FinancialWrite write) {
        Objects.requireNonNull(ownerId, "Proprietário obrigatório.");
        throw new AiProviderUnavailableException(
                "O processamento de áudio exige o perfil openai e a variável OPENAI_API_KEY."
        );
    }

    private String interpret(UUID ownerId, String originalMessage, FinancialWrite write) {
        commandPolicy.validate(originalMessage);

        AiCommandPolicy.Confirmation confirmation = commandPolicy.confirmation(originalMessage);
        if (confirmation.type() == null) {
            return queries.answer(ownerId, originalMessage, commandPolicy);
        }

        TransactionView saved = write.create(() -> createTransaction.execute(ownerId, confirmation.registration()));
        String typeLabel = confirmation.type() == TransactionType.INCOME ? "Receita" : "Despesa";
        return "%s de R$ %s registrada com sucesso na categoria %s. ID: %s"
                .formatted(typeLabel, saved.amount().toPlainString(), saved.category(), saved.id());
    }
}
