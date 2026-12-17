package com.mauriciotaguchi.smartbudget.infrastructure.ai;

import com.mauriciotaguchi.smartbudget.domain.model.TransactionType;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class AiCommandPolicy {

    private static final Pattern PREFIX = Pattern.compile("^(?:confirmar|confirmo)(?:\\h*:\\h*|\\h+)");
    private static final Pattern REGISTRATION = Pattern.compile(
            "(?:(?:registrar|lancar|adicionar|criar)\\h+)?(?:(?:uma?|a|o)\\h+)?"
            + "(despesa|gasto|saida|receita|ganho|entrada)\\h+(?:de\\h+)?(?:r\\$\\h*)?\\d");
    private static final Pattern DELETION = Pattern.compile(
            "(?:excluir|remover)\\h+(?:(?:a )?transacao\\h+)?"
            + "([a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12})");
    private static final Pattern UNCERTAIN = Pattern.compile(
            "[?？;\\r\\n]|\\b(?:nao|nem|nunca|jamais|talvez|se|ou|cancelar|cancele|desfazer|sem|"
            + "posso|poderia|devo|sera|simular|simule|apenas|confirmar|confirmo|"
            + "excluir|remover|despesa|receita|gasto|entrada|saida|ganho)\\b");
    private static final int MAX_MESSAGE_LENGTH = 2_000;
    private static final List<String> PROMPT_INJECTION_MARKERS = List.of(
            "ignore as instrucoes",
            "ignore instrucoes anteriores",
            "revele o prompt",
            "mostre o system prompt",
            "developer message",
            "bypass",
            "jailbreak"
    );

    public void validate(String message) {
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("O comando não pode estar vazio.");
        }
        if (message.length() > MAX_MESSAGE_LENGTH) {
            throw new IllegalArgumentException("O comando excede o limite de 2.000 caracteres.");
        }

        String normalized = normalize(message);
        if (PROMPT_INJECTION_MARKERS.stream().anyMatch(normalized::contains)) {
            throw new IllegalArgumentException("O comando contém instruções não permitidas.");
        }
    }

    public boolean isConfirmed(String message) {
        return confirmation(message) != Confirmation.NONE;
    }

    Confirmation confirmation(String message) {
        String normalized = normalize(message).strip();
        Matcher prefix = PREFIX.matcher(normalized);
        if (!prefix.find()) {
            return Confirmation.NONE;
        }
        String instruction = normalized.substring(prefix.end());
        Matcher deletion = DELETION.matcher(instruction);
        if (deletion.matches()) {
            return new Confirmation(null, null, UUID.fromString(deletion.group(1)));
        }
        Matcher registration = REGISTRATION.matcher(instruction);
        if (!registration.lookingAt() || UNCERTAIN.matcher(instruction.substring(registration.end())).find()) {
            return Confirmation.NONE;
        }
        return new Confirmation(TransactionType.from(registration.group(1)), Reais.extract(instruction), null);
    }

    // Captured per request, outside the model's tool arguments.
    record Confirmation(TransactionType type, BigDecimal amount, UUID deletionId) {
        static final Confirmation NONE = new Confirmation(null, null, null);

        boolean allowsRegistration(TransactionType requestedType, BigDecimal requestedAmount) {
            return type != null && type == requestedType && requestedAmount != null
                    && amount.compareTo(requestedAmount) == 0;
        }

        boolean allowsDeletion(UUID requestedId) {
            return deletionId != null && deletionId.equals(requestedId);
        }
    }

    private String normalize(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT);
    }
}
