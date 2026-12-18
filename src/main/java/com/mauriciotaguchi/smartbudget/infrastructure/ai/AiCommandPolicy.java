package com.mauriciotaguchi.smartbudget.infrastructure.ai;

import com.mauriciotaguchi.smartbudget.application.dto.CreateTransactionCommand;
import com.mauriciotaguchi.smartbudget.domain.model.FinancialTransaction;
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

    private static final Pattern CATEGORY_PATTERN = Pattern.compile("\\bcategoria\\h+[\\p{L}\\d_-]+");

    private static final Pattern PREFIX = Pattern.compile("^(?:confirmar|confirmo)(?:\\h*:\\h*|\\h+)");
    // Optional details are bounded. Arbitrary trailing prose cannot authorize a write.
    private static final Pattern REGISTRATION = Pattern.compile(
            "(?:(?:registrar|lancar|adicionar|criar) )?(?:(?:uma?|a|o) )?"
            + "(?<type>despesa|gasto|saida|receita|ganho|entrada) (?:de )?(?:r\\$ ?)?"
            + "(?<amount>\\d(?:[\\d.,]*\\d)?)(?: real| reais)?"
            + "(?: com (?:mercado|supermercado|restaurante|comida|cafe|combustivel|gasolina|"
            + "uber|onibus|metro|salario|trabalho|freelance|aluguel|condominio|energia|agua|"
            + "internet|reembolso de gastos))?"
            + "(?: na categoria \\p{L}[\\p{L}\\d_-]*)?[.!]?");
    private static final Pattern DELETION = Pattern.compile(
            "(?:excluir|remover) (?:(?:a )?transacao )?"
            + "([a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12})");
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
        if (message.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("O comando contém um caractere inválido.");
        }

        String normalized = normalize(message);
        if (PROMPT_INJECTION_MARKERS.stream().anyMatch(normalized::contains)) {
            throw new IllegalArgumentException("O comando contém instruções não permitidas.");
        }
    }

    public boolean isConfirmed(String message) {
        return confirmation(message) != Confirmation.NONE;
    }

    boolean isRegistrationPreview(String message) {
        return REGISTRATION.matcher(normalize(Reais.normalizeSpacing(message))).matches();
    }

    Confirmation confirmation(String message) {
        String normalized = normalize(Reais.normalizeSpacing(message));
        Matcher prefix = PREFIX.matcher(normalized);
        if (!prefix.find()) {
            return Confirmation.NONE;
        }
        String instruction = normalized.substring(prefix.end());
        Matcher deletion = DELETION.matcher(instruction);
        if (deletion.matches()) {
            return new Confirmation(null, null, null, UUID.fromString(deletion.group(1)));
        }
        Matcher registration = REGISTRATION.matcher(instruction);
        if (!registration.matches()) {
            return Confirmation.NONE;
        }
        return new Confirmation(TransactionType.from(registration.group("type")),
                Reais.parse(registration.group("amount")), extractCategory(message), null);
    }

    static String normalizedIntent(String message) {
        // A category such as SALDO or EXTRATO is data, including in an incomplete command.
        return CATEGORY_PATTERN.matcher(normalize(message)).replaceAll("");
    }

    String extractCategory(String originalMessage) {
        String normalized = normalize(originalMessage);
        if (CATEGORY_PATTERN.matcher(normalized).find()) {
            // The full grammar puts a custom category last. Detect its marker as the grammar
            // does, but keep the original accents and length of the value for validation.
            String command = Reais.normalizeSpacing(originalMessage);
            String category = command.substring(command.lastIndexOf(' ') + 1).replaceFirst("[.!]$", "");
            return FinancialTransaction.normalizeCategory(category);
        }

        if (containsAny(normalized, "mercado", "supermercado", "restaurante", "comida", "cafe")) {
            return "ALIMENTACAO";
        }
        if (containsAny(normalized, "combustivel", "gasolina", "uber", "onibus", "metro")) {
            return "TRANSPORTE";
        }
        if (containsAny(normalized, "salario", "trabalho", "freelance")) {
            return "TRABALHO";
        }
        if (containsAny(normalized, "aluguel", "condominio", "energia", "agua", "internet")) {
            return "MORADIA";
        }

        return "OUTROS";
    }

    static boolean containsAny(String text, String... terms) {
        for (String term : terms) {
            if (text.contains(term)) {
                return true;
            }
        }
        return false;
    }

    // Captured per request, outside the model's tool arguments.
    record Confirmation(TransactionType type, BigDecimal amount, String category, UUID deletionId) {
        static final Confirmation NONE = new Confirmation(null, null, null, null);

        boolean allowsRegistration(TransactionType requestedType, BigDecimal requestedAmount) {
            return type != null && type == requestedType && requestedAmount != null
                    && amount.compareTo(requestedAmount) == 0;
        }

        CreateTransactionCommand registration() {
            String description = type == TransactionType.INCOME ? "Receita via assistente" : "Despesa via assistente";
            return new CreateTransactionCommand(type, amount, description, category);
        }
    }

    static String normalize(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT);
    }
}
