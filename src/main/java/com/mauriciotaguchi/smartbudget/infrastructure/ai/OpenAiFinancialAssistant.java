package com.mauriciotaguchi.smartbudget.infrastructure.ai;

import com.mauriciotaguchi.smartbudget.infrastructure.idempotency.FinancialWrite;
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
    private static final String VOICE_RECEIPT = "Operação concluída. Consulte o extrato por texto.";
    private static final String VOICE_GUIDANCE =
            "Para consultar seu extrato, ver seu saldo ou revisar um lançamento, use o assistente de texto.";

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
            auditService.success(ownerId, "TEXT");
            return new AssistantTextResult(message, answer, "openai");
        } catch (RuntimeException exception) {
            auditService.failure(ownerId, "TEXT");
            throw exception;
        }
    }

    @Override
    public AssistantVoiceResult processVoice(UUID ownerId, Resource audio, FinancialWrite write) {
        Objects.requireNonNull(ownerId, "Proprietário obrigatório.");

        try {
            var previous = write.previousAnswer();
            String transcript = previous.isPresent() ? "" : provider(() -> transcriptionModel.transcribe(audio));
            // A transcript, statement, preview or stored receipt must never become a speech prompt.
            String answer = previous.isPresent() ? VOICE_RECEIPT : voiceReply(ownerId, transcript, write);
            byte[] generatedAudio = provider(() -> textToSpeechModel.call(answer));

            auditService.success(ownerId, "VOICE");
            return new AssistantVoiceResult(
                    transcript,
                    answer,
                    generatedAudio,
                    "openai"
            );
        } catch (RuntimeException exception) {
            auditService.failure(ownerId, "VOICE");
            throw exception;
        }
    }

    private String voiceReply(UUID ownerId, String transcript, FinancialWrite write) {
        commandPolicy.validate(transcript);
        var confirmation = commandPolicy.confirmation(transcript);
        if (confirmation == AiCommandPolicy.Confirmation.NONE) return VOICE_GUIDANCE;
        executeConfirmed(ownerId, confirmation, write);
        return VOICE_RECEIPT;
    }

    private String generateAnswer(UUID ownerId, String message, FinancialWrite write) {
        commandPolicy.validate(message);
        var confirmation = commandPolicy.confirmation(message);
        if (confirmation == AiCommandPolicy.Confirmation.NONE) {
            return financialToolsFactory.localAnswer(ownerId, message, commandPolicy);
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
        String result = write.previousAnswer().orElseGet(tools::acknowledgement);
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
