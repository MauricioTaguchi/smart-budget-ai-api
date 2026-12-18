package com.mauriciotaguchi.smartbudget.infrastructure.ai;

import com.mauriciotaguchi.smartbudget.application.dto.FinancialSummary;
import com.mauriciotaguchi.smartbudget.application.dto.TransactionView;
import com.mauriciotaguchi.smartbudget.application.usecase.GetFinancialSummaryUseCase;
import com.mauriciotaguchi.smartbudget.application.usecase.ListTransactionsUseCase;
import com.mauriciotaguchi.smartbudget.domain.model.TransactionType;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.mauriciotaguchi.smartbudget.infrastructure.ai.AiCommandPolicy.containsAny;
import static com.mauriciotaguchi.smartbudget.infrastructure.ai.AiCommandPolicy.normalizedIntent;

/** Only authenticated callers receive these replies. Never attach this reader to a model. */
final class LocalFinancialQueries {

    private static final Pattern PREVIEW_TYPE = Pattern.compile(
            "\\b(?:(despesas?|gastos?|gastei|paguei|comprei|saidas?)"
            + "|receitas?|recebi|ganhei|ganhos?|salarios?|entradas?)\\b"
    );

    private final ListTransactionsUseCase listTransactions;
    private final GetFinancialSummaryUseCase getSummary;

    LocalFinancialQueries(ListTransactionsUseCase listTransactions, GetFinancialSummaryUseCase getSummary) {
        this.listTransactions = listTransactions;
        this.getSummary = getSummary;
    }

    String answer(UUID ownerId, String originalMessage, AiCommandPolicy commandPolicy) {
        String message = normalizedIntent(originalMessage);

        if (containsAny(message, "saldo", "resumo", "quanto tenho", "quanto gastei")) {
            return formatSummary(getSummary.execute(ownerId));
        }

        if (containsAny(message, "listar", "liste", "extrato", "transacoes", "movimentacoes",
                "lancamentos", "historico", "ultimos gastos", "gastos recentes")) {
            return formatTransactions(listTransactions.execute(ownerId, 0, ListTransactionsUseCase.DEFAULT_SIZE));
        }

        TransactionType type = detectPreviewType(message);
        if (type != null) {
            // Validate numeric syntax even in previews. Don't quote an amount from ambiguous prose.
            BigDecimal amount = Reais.previewAmount(originalMessage);
            String label = type == TransactionType.INCOME ? "receita" : "despesa";
            String preview = commandPolicy.isRegistrationPreview(originalMessage)
                    ? "%s de R$ %s na categoria %s".formatted(label, amount.toPlainString(),
                            commandPolicy.extractCategory(originalMessage))
                    : label;
            return "Confirme antes de salvar: %s. Nenhum lançamento foi feito. ".formatted(preview)
                    + "Envie CONFIRMAR, o tipo e um único valor numérico em reais.";
        }

        return """
                Não entendi o comando. Tente algo como:
                "Registre uma despesa de 89,90 com mercado na categoria alimentação",
                "Recebi uma receita de 3500 de salário",
                "Qual é o meu saldo?" ou "Liste minhas transações".
                """.trim();
    }

    private TransactionType detectPreviewType(String message) {
        Matcher match = PREVIEW_TYPE.matcher(message);
        if (!match.find()) {
            return null;
        }
        return match.group(1) != null ? TransactionType.EXPENSE : TransactionType.INCOME;
    }

    private String formatSummary(FinancialSummary summary) {
        return """
                Resumo financeiro:
                receitas: R$ %s;
                despesas: R$ %s;
                saldo: R$ %s;
                transações cadastradas: %d.
                """.formatted(
                summary.totalIncome().toPlainString(),
                summary.totalExpense().toPlainString(),
                summary.balance().toPlainString(),
                summary.transactionCount()
        ).replace("\n", " ").trim();
    }

    private String formatTransactions(ListTransactionsUseCase.Page page) {
        List<TransactionView> transactions = page.items();
        if (transactions.isEmpty()) {
            return "Nenhuma transação foi cadastrada.";
        }

        StringBuilder result = new StringBuilder("Transações: ");

        for (int index = 0; index < transactions.size(); index++) {
            TransactionView transaction = transactions.get(index);
            result.append("%s de R$ %s em %s (%s)"
                    .formatted(
                            transaction.type(),
                            transaction.amount().toPlainString(),
                            transaction.category(),
                            transaction.description()
                    ));

            if (index < transactions.size() - 1) {
                result.append("; ");
            }
        }

        if (page.hasNext()) {
            result.append(". Mostrando os %d lançamentos mais recentes. ".formatted(transactions.size()))
                    .append("Para continuar, consulte GET /api/transactions?page=1&size=")
                    .append(ListTransactionsUseCase.DEFAULT_SIZE).append(".");
        }
        return result.toString();
    }
}
