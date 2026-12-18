package com.mauriciotaguchi.smartbudget.infrastructure.ai;

import org.springframework.core.io.Resource;
import com.mauriciotaguchi.smartbudget.infrastructure.idempotency.FinancialWrite;
import java.util.UUID;

public interface FinancialAssistant {

    default AssistantTextResult processText(UUID ownerId, String message) {
        return processText(ownerId, message, FinancialWrite.UNKEYED);
    }

    AssistantTextResult processText(UUID ownerId, String message, FinancialWrite write);

    default AssistantVoiceResult processVoice(UUID ownerId, Resource audio) {
        return processVoice(ownerId, audio, FinancialWrite.UNKEYED);
    }

    AssistantVoiceResult processVoice(UUID ownerId, Resource audio, FinancialWrite write);
}
