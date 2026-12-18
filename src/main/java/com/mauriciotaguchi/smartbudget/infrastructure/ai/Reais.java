package com.mauriciotaguchi.smartbudget.infrastructure.ai;

import java.math.BigDecimal;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class Reais {
    // Only previews search free text. A confirmation supplies an exact amount token.
    private static final Pattern CANDIDATE = Pattern.compile(
            "(?i)(?<!\\S)(?:R\\$\\h*)?([^\\s\\p{L}\\d]*\\d\\S*)");
    private static final Pattern GROUPED = Pattern.compile("[1-9]\\d{0,2}(?:\\.\\d{3})+(?:,\\d{1,2})?");
    private static final Pattern UNGROUPED = Pattern.compile("\\d+(?:[.,]\\d{1,2})?");

    private Reais() {}

    static String normalizeSpacing(String text) {
        return text.replaceAll("\\h+", " ").strip();
    }

    static BigDecimal previewAmount(String text) {
        String command = normalizeSpacing(text);
        Matcher match = CANDIDATE.matcher(command);
        if (!match.find()) {
            throw new IllegalArgumentException("Não encontrei um valor no comando.");
        }
        String token = match.group(1);
        if (match.end() == command.length()) {
            token = token.replaceFirst("[.!?]$", "");
        }
        if (match.find()) {
            throw new IllegalArgumentException("Informe apenas um valor por lançamento.");
        }
        return parse(token);
    }

    static BigDecimal parse(String token) {
        if (GROUPED.matcher(token).matches()) {
            token = token.replace(".", "");
        } else if (!UNGROUPED.matcher(token).matches()) {
            throw new IllegalArgumentException("Valor inválido. Use, por exemplo, 89,90 ou 1.200,50.");
        }
        BigDecimal amount = new BigDecimal(token.replace(',', '.')).setScale(2);
        if (amount.signum() <= 0 || amount.precision() > 19) {
            throw new IllegalArgumentException("Informe um valor positivo com até 17 dígitos antes dos centavos.");
        }
        return amount;
    }
}
