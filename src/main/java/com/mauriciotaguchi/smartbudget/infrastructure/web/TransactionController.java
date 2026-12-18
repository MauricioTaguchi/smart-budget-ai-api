package com.mauriciotaguchi.smartbudget.infrastructure.web;

import com.mauriciotaguchi.smartbudget.application.dto.CreateTransactionCommand;
import com.mauriciotaguchi.smartbudget.application.dto.FinancialSummary;
import com.mauriciotaguchi.smartbudget.application.dto.TransactionView;
import com.mauriciotaguchi.smartbudget.application.usecase.CreateTransactionUseCase;
import com.mauriciotaguchi.smartbudget.application.usecase.DeleteTransactionUseCase;
import com.mauriciotaguchi.smartbudget.application.usecase.GetFinancialSummaryUseCase;
import com.mauriciotaguchi.smartbudget.application.usecase.ListTransactionsUseCase;
import com.mauriciotaguchi.smartbudget.domain.model.TransactionType;
import com.mauriciotaguchi.smartbudget.infrastructure.idempotency.FinancialIdempotency;
import com.mauriciotaguchi.smartbudget.infrastructure.idempotency.FinancialIdempotency.Operation;
import com.mauriciotaguchi.smartbudget.infrastructure.security.AuthenticatedPrincipal;
import com.mauriciotaguchi.smartbudget.infrastructure.web.dto.CreateTransactionRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/transactions")
public class TransactionController {

    private final CreateTransactionUseCase createTransaction;
    private final ListTransactionsUseCase listTransactions;
    private final GetFinancialSummaryUseCase getSummary;
    private final DeleteTransactionUseCase deleteTransaction;
    private final FinancialIdempotency idempotency;

    public TransactionController(
            CreateTransactionUseCase createTransaction,
            ListTransactionsUseCase listTransactions,
            GetFinancialSummaryUseCase getSummary,
            DeleteTransactionUseCase deleteTransaction,
            FinancialIdempotency idempotency
    ) {
        this.createTransaction = createTransaction;
        this.listTransactions = listTransactions;
        this.getSummary = getSummary;
        this.deleteTransaction = deleteTransaction;
        this.idempotency = idempotency;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public TransactionView create(@AuthenticationPrincipal AuthenticatedPrincipal principal,
                                  @RequestHeader(value = FinancialIdempotency.HEADER, required = false) String key,
                                  @Valid @RequestBody CreateTransactionRequest request) {
        var command = new CreateTransactionCommand(
                TransactionType.from(request.type()),
                request.amount(),
                request.description(),
                request.category()
        );
        var write = idempotency.bind(principal.id(), Operation.CREATE, key, command.type().name(),
                command.amount().stripTrailingZeros().toString(), command.description(), command.category());
        return write.create(() -> createTransaction.execute(principal.id(), command));
    }

    @GetMapping
    public ResponseEntity<List<TransactionView>> list(@AuthenticationPrincipal AuthenticatedPrincipal principal,
                                                       @RequestParam MultiValueMap<String, String> params) {
        int page = pageParameter(params, "page", 0);
        int size = pageParameter(params, "size", ListTransactionsUseCase.DEFAULT_SIZE);
        var result = listTransactions.execute(principal.id(), page, size);
        return ResponseEntity.ok()
                .header("X-Page", Integer.toString(page))
                .header("X-Page-Size", Integer.toString(size))
                .header("X-Has-Next", Boolean.toString(result.hasNext()))
                .body(result.items());
    }

    private static int pageParameter(MultiValueMap<String, String> params, String name, int fallback) {
        var values = params.get(name);
        if (values == null) return fallback;
        if (values.size() != 1 || !values.get(0).matches("[0-9]+")) {
            throw new IllegalArgumentException("Informe um único número inteiro não negativo para " + name + ".");
        }
        try {
            return Integer.parseInt(values.get(0));
        } catch (NumberFormatException overflow) {
            throw new IllegalArgumentException("Número fora do limite para " + name + ".");
        }
    }

    @GetMapping("/summary")
    public FinancialSummary summary(@AuthenticationPrincipal AuthenticatedPrincipal principal) {
        return getSummary.execute(principal.id());
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@AuthenticationPrincipal AuthenticatedPrincipal principal, @PathVariable UUID id,
                       @RequestHeader(value = FinancialIdempotency.HEADER, required = false) String key) {
        var write = idempotency.bind(principal.id(), Operation.DELETE, key, id.toString());
        write.delete(id, () -> deleteTransaction.execute(principal.id(), id));
    }
}
