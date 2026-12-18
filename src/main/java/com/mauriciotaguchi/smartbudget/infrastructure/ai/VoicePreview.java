package com.mauriciotaguchi.smartbudget.infrastructure.ai;

import com.mauriciotaguchi.smartbudget.domain.model.TransactionType;

import java.util.UUID;

/** A suggestion for the authenticated caller, never a reusable authorization. */
public record VoicePreview(boolean readOnly, Action action, TransactionType type, String amount,
                           String category, UUID transactionId, String guidance) {
    public enum Action { CREATE, DELETE, NONE, PREVIOUS }

    private static final String GUIDANCE = "A voz não altera o extrato. Revise os dados e use o assistente de texto. "
            + "Para registrar, envie CONFIRMAR com o tipo e o valor em reais. "
            + "Para excluir, envie CONFIRMAR excluir e o identificador da transação.";

    static VoicePreview previous() {
        return new VoicePreview(true, Action.PREVIOUS, null, null, null, null,
                "Um pedido anterior já foi processado. Confira seu extrato antes de confirmar por texto.");
    }

    static VoicePreview from(AiCommandPolicy policy, String transcript) {
        policy.validate(transcript);
        var suggestion = policy.confirmation(transcript);
        if (suggestion == AiCommandPolicy.Confirmation.NONE) {
            // Also allow strict, unsigned commands such as "despesa de 10" as suggestions.
            suggestion = policy.confirmation("CONFIRMAR " + transcript);
        }
        if (suggestion.type() != null) {
            return new VoicePreview(true, Action.CREATE, suggestion.type(), suggestion.amount().toPlainString(),
                    suggestion.category(), null, GUIDANCE);
        }
        if (suggestion.deletionId() != null) {
            return new VoicePreview(true, Action.DELETE, null, null, null, suggestion.deletionId(), GUIDANCE);
        }
        return new VoicePreview(true, Action.NONE, null, null, null, null, GUIDANCE);
    }

    @Override public String toString() { return "VoicePreview[redacted]"; }
}
