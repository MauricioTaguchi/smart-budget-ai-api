package com.mauriciotaguchi.smartbudget.infrastructure.ai;

import com.mauriciotaguchi.smartbudget.application.dto.CreateTransactionCommand;
import com.mauriciotaguchi.smartbudget.application.dto.FinancialSummary;
import com.mauriciotaguchi.smartbudget.application.dto.TransactionView;
import com.mauriciotaguchi.smartbudget.application.usecase.CreateTransactionUseCase;
import com.mauriciotaguchi.smartbudget.application.usecase.DeleteTransactionUseCase;
import com.mauriciotaguchi.smartbudget.application.usecase.GetFinancialSummaryUseCase;
import com.mauriciotaguchi.smartbudget.application.usecase.ListTransactionsUseCase;
import com.mauriciotaguchi.smartbudget.domain.model.TransactionType;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

public class FinancialTools {

    private final UUID ownerId;
    private final AiCommandPolicy.Confirmation confirmation;
    private final AtomicBoolean confirmationUsed = new AtomicBoolean();

    private final CreateTransactionUseCase createTransaction;
    private final ListTransactionsUseCase listTransactions;
    private final GetFinancialSummaryUseCase getSummary;
    private final DeleteTransactionUseCase deleteTransaction;

    public FinancialTools(
            UUID ownerId,
            AiCommandPolicy.Confirmation confirmation,
            CreateTransactionUseCase createTransaction,
            ListTransactionsUseCase listTransactions,
            GetFinancialSummaryUseCase getSummary,
            DeleteTransactionUseCase deleteTransaction
    ) {
        this.ownerId = java.util.Objects.requireNonNull(ownerId, "Proprietário obrigatório.");
        this.confirmation = java.util.Objects.requireNonNull(confirmation);
        this.createTransaction = createTransaction;
        this.listTransactions = listTransactions;
        this.getSummary = getSummary;
        this.deleteTransaction = deleteTransaction;
    }

    @Tool(description = """
            Registra uma transação financeira real no sistema.
            Use INCOME para receita e EXPENSE para despesa.
            O valor deve ser positivo.
            """)
    public TransactionView registerTransaction(
            @ToolParam(description = "Tipo: INCOME ou EXPENSE") String type,
            @ToolParam(description = "Valor positivo da transação") BigDecimal amount,
            @ToolParam(description = "Descrição objetiva da transação") String description,
            @ToolParam(description = "Categoria financeira") String category,
            @ToolParam(description = "Verdadeiro somente após confirmação explícita do usuário") boolean confirmed
    ) {
        TransactionType transactionType = TransactionType.from(type);
        requireConfirmation(confirmed && confirmation.allowsRegistration(transactionType, amount));
        return createTransaction.execute(ownerId, new CreateTransactionCommand(
                transactionType,
                amount,
                description,
                category
        ));
    }

    @Tool(description = "Consulta o resumo financeiro com receitas, despesas, saldo e quantidade de transações.")
    public FinancialSummary getFinancialSummary() {
        return getSummary.execute(ownerId);
    }

    @Tool(description = "Lista as transações financeiras cadastradas, da mais recente para a mais antiga.")
    public List<TransactionView> listFinancialTransactions() {
        return listTransactions.execute(ownerId);
    }

    @Tool(description = "Exclui uma transação financeira pelo identificador UUID.")
    public String deleteFinancialTransaction(
            @ToolParam(description = "UUID da transação") String transactionId,
            @ToolParam(description = "Verdadeiro somente após confirmação explícita do usuário") boolean confirmed
    ) {
        UUID id = UUID.fromString(transactionId);
        requireConfirmation(confirmed && confirmation.allowsDeletion(id));
        deleteTransaction.execute(ownerId, id);
        return "Transação excluída com sucesso.";
    }

    private void requireConfirmation(boolean confirmed) {
        if (!confirmed) {
            throw new IllegalArgumentException("A operação exige confirmação explícita.");
        }
        if (!confirmationUsed.compareAndSet(false, true)) {
            throw new IllegalArgumentException("Este comando já foi usado. Confira o extrato antes de repetir.");
        }
    }
}
