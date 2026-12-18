package com.mauriciotaguchi.smartbudget.application.usecase;

import com.mauriciotaguchi.smartbudget.application.dto.TransactionView;
import com.mauriciotaguchi.smartbudget.domain.repository.TransactionRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;
import java.util.Objects;

@Service
public class ListTransactionsUseCase {

    public static final int DEFAULT_SIZE = 50;
    private static final int MAX_SIZE = 100;
    private final TransactionRepository repository;

    public ListTransactionsUseCase(TransactionRepository repository) {
        this.repository = repository;
    }

    @Transactional(readOnly = true)
    public Page execute(UUID ownerId, int page, int size) {
        validatePage(ownerId, page, size);
        return view(repository.findPageByOwnerId(ownerId, page, size));
    }

    @Transactional(readOnly = true)
    public Page expenses(UUID ownerId, int page, int size) {
        validatePage(ownerId, page, size);
        return view(repository.findExpensePageByOwnerId(ownerId, page, size));
    }

    private static void validatePage(UUID ownerId, int page, int size) {
        Objects.requireNonNull(ownerId, "Proprietário obrigatório.");
        // JPA accepts an int offset. Check the product before building the query.
        if (page < 0 || size < 1 || size > MAX_SIZE || (long) page * size > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Use página a partir de 0 e tamanho entre 1 e 100, dentro do limite de paginação.");
        }
    }

    private static Page view(TransactionRepository.StatementPage slice) {
        return new Page(slice.items().stream().map(TransactionView::from).toList(), slice.hasNext());
    }

    public record Page(List<TransactionView> items, boolean hasNext) {}
}
