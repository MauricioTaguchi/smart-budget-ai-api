package com.mauriciotaguchi.smartbudget.infrastructure.ai;

import com.mauriciotaguchi.smartbudget.infrastructure.idempotency.FinancialWrite;
import com.mauriciotaguchi.smartbudget.infrastructure.idempotency.VoiceReceipt;
import org.springframework.ai.audio.transcription.TranscriptionModel;
import org.springframework.ai.audio.tts.TextToSpeechModel;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import java.util.UUID;
import java.util.Objects;
import java.util.function.Supplier;

@Service
@Profile("openai")
public class OpenAiFinancialAssistant implements FinancialAssistant {

    private static final String SYSTEM_PROMPT = """
            O servidor já validou a confirmação explícita da operação.
            Para CONFIRMAR INCOME ou CONFIRMAR EXPENSE chame registerTransaction
            com o tipo e o valor recebidos e confirmed=true.
            Para CONFIRMAR EXCLUSÃO chame deleteFinancialTransaction com confirmed=true.
            Use uma única ferramenta e não solicite dados adicionais.
            """;

    private final ChatClient chatClient;
    private final TranscriptionModel transcriptionModel;
    private final TextToSpeechModel textToSpeechModel;
    private final AiAuditService auditService;
    private final AiCommandPolicy commandPolicy;
    private final FinancialToolsFactory financialToolsFactory;

    public OpenAiFinancialAssistant(
            ChatClient.Builder chatClientBuilder,
            FinancialToolsFactory financialToolsFactory,
            TranscriptionModel transcriptionModel,
            TextToSpeechModel textToSpeechModel,
            AiAuditService auditService,
            AiCommandPolicy commandPolicy
    ) {
        this.chatClient = chatClientBuilder
                .defaultSystem(SYSTEM_PROMPT)
                .build();
        this.financialToolsFactory = financialToolsFactory;
        this.transcriptionModel = transcriptionModel;
        this.textToSpeechModel = textToSpeechModel;
        this.auditService = auditService;
        this.commandPolicy = commandPolicy;
    }

    @Override
    public AssistantTextResult processText(UUID ownerId, String message, FinancialWrite write) {
        Objects.requireNonNull(ownerId, "Proprietário obrigatório.");
        try {
            String answer = write.previousAnswer().orElseGet(() -> generateAnswer(ownerId, message, write));
            return new AssistantTextResult(message, answer, "openai");
        } catch (RuntimeException exception) {
            auditService.failure(ownerId, "TEXT");
            throw exception;
        }
    }

    @Override
    public AssistantVoiceResult processVoice(UUID ownerId, Resource audio, VoiceReceipt receipt, boolean synthesize) {
        Objects.requireNonNull(ownerId, "Proprietário obrigatório.");
        try {
            VoicePreview preview = receipt.alreadyProcessed() ? VoicePreview.previous()
                    : VoicePreview.from(commandPolicy, provider(() -> transcriptionModel.transcribe(audio)));
            // Only fixed guidance, never a transcript or financial field, reaches speech synthesis.
            byte[] generatedAudio = synthesize ? provider(() -> textToSpeechModel.call(preview.guidance())) : null;
            auditService.success(ownerId, "VOICE");
            return new AssistantVoiceResult(preview, generatedAudio, "openai");
        } catch (RuntimeException exception) {
            auditService.failure(ownerId, "VOICE");
            throw exception;
        }
    }

    private String generateAnswer(UUID ownerId, String message, FinancialWrite write) {
        commandPolicy.validate(message);
        var confirmation = commandPolicy.confirmation(message);
        if (confirmation == AiCommandPolicy.Confirmation.NONE) {
            String answer = financialToolsFactory.localAnswer(ownerId, message, commandPolicy);
            auditService.success(ownerId, "TEXT");
            return answer;
        }
        return executeConfirmed(ownerId, confirmation, write);
    }

    private String executeConfirmed(UUID ownerId, AiCommandPolicy.Confirmation confirmation, FinancialWrite write) {
        var tools = financialToolsFactory.forOwner(ownerId, confirmation, write);
        String instruction = confirmation.deletionId() != null
                ? "CONFIRMAR EXCLUSÃO"
                : "CONFIRMAR " + confirmation.type().name() + " " + confirmation.amount().toPlainString();
        try {
            chatClient.prompt(instruction).tools(tools).call().content();
        } catch (RuntimeException failure) {
            // A callback may have committed before the response was interrupted.
            // Discard provider errors and rely on the same local outcome check below.
        }
        // Never turn an already committed callback into a failure by reading the database again.
        String result = tools.finish();
        if (result == null) result = write.previousAnswer().orElse(null);
        if (result == null) {
            throw new AiProviderUnavailableException("Operação sem confirmação do servidor. Confira o extrato.");
        }
        return result;
    }

    private static <T> T provider(Supplier<T> call) {
        try {
            return call.get();
        } catch (RuntimeException failure) {
            throw new AiProviderUnavailableException("O serviço do assistente está indisponível. Confira o extrato.");
        }
    }
}
