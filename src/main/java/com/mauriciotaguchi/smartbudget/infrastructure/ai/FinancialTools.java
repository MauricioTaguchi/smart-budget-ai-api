package com.mauriciotaguchi.smartbudget.infrastructure.ai;

import com.mauriciotaguchi.smartbudget.application.usecase.CreateTransactionUseCase;
import com.mauriciotaguchi.smartbudget.application.usecase.DeleteTransactionUseCase;
import com.mauriciotaguchi.smartbudget.domain.model.TransactionType;
import com.mauriciotaguchi.smartbudget.infrastructure.idempotency.FinancialWrite;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** Only write acknowledgements cross the callback boundary. */
public class FinancialTools {

    private final UUID ownerId;
    private final AiCommandPolicy.Confirmation confirmation;
    private final AtomicBoolean confirmationUsed = new AtomicBoolean();
    private final CreateTransactionUseCase createTransaction;
    private final DeleteTransactionUseCase deleteTransaction;
    private final FinancialWrite write;
    private volatile String acknowledgement;
    private volatile RuntimeException localFailure;

    FinancialTools(UUID ownerId, AiCommandPolicy.Confirmation confirmation,
                   CreateTransactionUseCase createTransaction, DeleteTransactionUseCase deleteTransaction,
                   FinancialWrite write) {
        this.ownerId = Objects.requireNonNull(ownerId, "Proprietário obrigatório.");
        this.confirmation = Objects.requireNonNull(confirmation);
        this.createTransaction = createTransaction;
        this.deleteTransaction = deleteTransaction;
        this.write = Objects.requireNonNull(write);
    }

    @Tool(description = "Registra uma transação com os dados confirmados.", returnDirect = true)
    public String registerTransaction(
            @ToolParam(description = "Tipo: INCOME ou EXPENSE") String type,
            @ToolParam(description = "Valor positivo em reais") BigDecimal amount,
            @ToolParam(description = "Verdadeiro somente após confirmação explícita do usuário") boolean confirmed
    ) {
        requireConfirmation(confirmed && confirmation.allowsRegistration(TransactionType.from(type), amount));
        return execute(() -> write.create(() -> createTransaction.execute(ownerId, confirmation.registration())),
                "Transação registrada com sucesso.");
    }

    @Tool(description = "Exclui a transação já selecionada e confirmada no servidor.", returnDirect = true)
    public String deleteFinancialTransaction(
            @ToolParam(description = "Verdadeiro somente após confirmação explícita do usuário") boolean confirmed
    ) {
        UUID id = confirmation.deletionId();
        requireConfirmation(confirmed && id != null);
        return execute(() -> write.delete(id, () -> deleteTransaction.execute(ownerId, id)),
                "Transação excluída com sucesso.");
    }

    String acknowledgement() {
        if (localFailure != null) throw localFailure;
        return acknowledgement;
    }

    private String execute(Runnable operation, String success) {
        try {
            operation.run();
        } catch (RuntimeException failure) {
            // A model may receive callback errors. Never include repository or request details.
            localFailure = failure;
            throw new IllegalStateException("Não foi possível concluir a operação.");
        }
        acknowledgement = success;
        return success;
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
