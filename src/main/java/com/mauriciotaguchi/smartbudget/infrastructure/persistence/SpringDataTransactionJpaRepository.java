package com.mauriciotaguchi.smartbudget.infrastructure.persistence;

import com.mauriciotaguchi.smartbudget.domain.repository.TransactionTotal;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

interface SpringDataTransactionJpaRepository
        extends JpaRepository<TransactionJpaEntity, UUID> {
    Slice<TransactionJpaEntity> findByOwnerIdOrderByOccurredAtDescIdDesc(UUID ownerId, Pageable pageable);

    @Query("""
            select new com.mauriciotaguchi.smartbudget.domain.repository.TransactionTotal(
                t.type, sum(t.amount), count(t))
            from TransactionJpaEntity t where t.ownerId = :ownerId group by t.type
            """)
    List<TransactionTotal> totalsByOwnerId(@Param("ownerId") UUID ownerId);

    Optional<TransactionJpaEntity> findByIdAndOwnerId(UUID id, UUID ownerId);

    @Modifying
    @Query("delete from TransactionJpaEntity t where t.id = :id and t.ownerId = :ownerId")
    int deleteOwned(@Param("id") UUID id, @Param("ownerId") UUID ownerId);
}
