package com.mauriciotaguchi.smartbudget.infrastructure.ai;

import com.mauriciotaguchi.smartbudget.application.dto.FinancialSummary;
import com.mauriciotaguchi.smartbudget.application.dto.TransactionView;
import com.mauriciotaguchi.smartbudget.application.usecase.GetFinancialSummaryUseCase;
import com.mauriciotaguchi.smartbudget.application.usecase.ListTransactionsUseCase;
import com.mauriciotaguchi.smartbudget.domain.model.TransactionType;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.mauriciotaguchi.smartbudget.infrastructure.ai.AiCommandPolicy.containsAny;
import static com.mauriciotaguchi.smartbudget.infrastructure.ai.AiCommandPolicy.normalizedIntent;

/** Only authenticated callers receive these replies. Never attach this reader to a model. */
final class LocalFinancialQueries {

    private static final String LIST_PREFIX =
            "(?:(?:mostre(?:-me)?|me mostre|mostrar|listar|liste|ver|quero ver|quais(?: sao| foram)?) )?";
    private static final Pattern STATEMENT = Pattern.compile(LIST_PREFIX
            + "(?:(?:o )?(?:meu )?(?:extrato|historico)|(?:as )?(?:minhas )?(?:ultimas )?(?:transacoes|movimentacoes)"
            + "|(?:os )?(?:meus )?(?:ultimos )?lancamentos)");
    private static final Pattern SUMMARY = Pattern.compile(
            "(?:(?:qual(?: e)?|mostre|ver|quero ver) )?(?:o )?(?:meu )?(?:saldo(?: atual)?|resumo(?: financeiro)?)"
            + "|quanto (?:eu )?tenho");
    private static final Pattern EXPENSE_LIST = Pattern.compile(LIST_PREFIX
            + "(?:(?:os )?(?:meus )?(?:ultimos )?gastos|(?:as )?(?:minhas )?(?:ultimas )?despesas)"
            + "(?: recentes)?(?: pagina ([1-9][0-9]{0,8}))?");
    private static final Pattern EXPENSE_TOTAL = Pattern.compile("quanto (?:eu )?gastei(?: (.+))?");
    private static final String CLARIFY = "Não reconheci esse filtro ou período. "
            + "Tente “Quanto gastei ontem?”, “Quanto gastei em 12/2026?” ou “Gastos recentes”.";

    private static final Pattern PREVIEW_TYPE = Pattern.compile(
            "\\b(?:(despesas?|gastos?|gastei|paguei|comprei|saidas?)"
            + "|receitas?|recebi|ganhei|ganhos?|salarios?|entradas?)\\b"
    );

    private final ListTransactionsUseCase listTransactions;
    private final GetFinancialSummaryUseCase getSummary;
    private final Clock clock;

    LocalFinancialQueries(ListTransactionsUseCase listTransactions, GetFinancialSummaryUseCase getSummary) {
        this(listTransactions, getSummary, Clock.systemUTC());
    }

    LocalFinancialQueries(ListTransactionsUseCase listTransactions, GetFinancialSummaryUseCase getSummary, Clock clock) {
        this.clock = clock.withZone(ZoneOffset.UTC);
        this.listTransactions = listTransactions;
        this.getSummary = getSummary;
    }

    String answer(UUID ownerId, String originalMessage, AiCommandPolicy commandPolicy) {
        // Match the entire question, including qualifiers. Stripping a category
        // before matching could silently turn a filtered request into a global one.
        String query = AiCommandPolicy.normalize(Reais.normalizeSpacing(originalMessage))
                .replaceFirst("[.!?]+$", "").strip();
        Matcher spending = EXPENSE_TOTAL.matcher(query);
        if (spending.matches()) {
            return expenseTotal(ownerId, spending.group(1));
        }
        Matcher expenses = EXPENSE_LIST.matcher(query);
        if (expenses.matches()) {
            int number = expenses.group(1) == null ? 1 : Integer.parseInt(expenses.group(1));
            if ((long) (number - 1) * ListTransactionsUseCase.DEFAULT_SIZE > Integer.MAX_VALUE) return CLARIFY;
            var page = listTransactions.expenses(ownerId, number - 1, ListTransactionsUseCase.DEFAULT_SIZE);
            return formatTransactions(page, number);
        }
        if (SUMMARY.matcher(query).matches()) {
            return formatSummary(getSummary.execute(ownerId));
        }
        if (STATEMENT.matcher(query).matches()) {
            return formatTransactions(listTransactions.execute(ownerId, 0, ListTransactionsUseCase.DEFAULT_SIZE), 0);
        }

        String message = Reais.normalizeSpacing(normalizedIntent(originalMessage));
        if (containsAny(message, "saldo", "resumo", "quanto", "listar", "liste", "extrato", "transacoes",
                "movimentacoes", "lancamentos", "historico", "ultimos gastos", "gastos recentes",
                "ultimas despesas", "despesas recentes") || message.startsWith("gastos ")
                || message.startsWith("despesas ")) {
            return CLARIFY;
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

    private String expenseTotal(UUID ownerId, String requestedPeriod) {
        if (requestedPeriod == null || requestedPeriod.equals("no total") || requestedPeriod.equals("ao todo")) {
            return "Despesas em todo o histórico somam R$ "
                    + getSummary.execute(ownerId).totalExpense().setScale(2).toPlainString() + ".";
        }
        return SpendingPeriod.parse(requestedPeriod, LocalDate.now(clock)).map(period -> {
            BigDecimal sum = getSummary.expenses(ownerId, period.startInclusive(), period.endExclusive());
            return "Despesas " + period.label() + " somam R$ " + sum.setScale(2).toPlainString() + ".";
        }).orElse(CLARIFY);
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

    private String formatTransactions(ListTransactionsUseCase.Page page, int expensePage) {
        List<TransactionView> transactions = page.items();
        if (transactions.isEmpty()) {
            if (expensePage > 0) return "Nenhuma despesa na página " + expensePage + ".";
            return "Nenhuma transação foi cadastrada.";
        }

        StringBuilder result = new StringBuilder(expensePage > 0
                ? "Despesas recentes, página " + expensePage + ". " : "Transações: ");

        for (int index = 0; index < transactions.size(); index++) {
            TransactionView transaction = transactions.get(index);
            result.append("%s de R$ %s em %s (%s)"
                    .formatted(
                            expensePage > 0 ? "Despesa" : transaction.type(),
                            transaction.amount().toPlainString(),
                            transaction.category(),
                            transaction.description()
                    ));

            if (index < transactions.size() - 1) {
                result.append(expensePage > 0 ? ". " : "; ");
            }
        }

        if (page.hasNext() && expensePage > 0) {
            result.append(". Para continuar, envie “Gastos recentes página ").append(expensePage + 1).append("”.");
        } else if (page.hasNext()) {
            result.append(". Mostrando os %d lançamentos mais recentes. ".formatted(transactions.size()))
                    .append("Para continuar, consulte GET /api/transactions?page=1&size=")
                    .append(ListTransactionsUseCase.DEFAULT_SIZE).append(".");
        }
        return result.toString();
    }
}
