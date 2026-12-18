package com.mauriciotaguchi.smartbudget.infrastructure.ai;

import com.mauriciotaguchi.smartbudget.infrastructure.idempotency.FinancialWrite;
import com.mauriciotaguchi.smartbudget.infrastructure.idempotency.VoiceReceipt;
import org.springframework.core.io.Resource;

import java.util.UUID;

public interface FinancialAssistant {

    AssistantTextResult processText(UUID ownerId, String message, FinancialWrite write);

    default AssistantVoiceResult processVoice(UUID ownerId, Resource audio, VoiceReceipt receipt, boolean synthesize) {
        throw new AiProviderUnavailableException(
                "O processamento de áudio exige o perfil openai e a variável OPENAI_API_KEY."
        );
    }
}
