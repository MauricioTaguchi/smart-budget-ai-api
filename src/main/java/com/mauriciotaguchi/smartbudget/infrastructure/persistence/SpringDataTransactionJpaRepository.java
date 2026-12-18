package com.mauriciotaguchi.smartbudget.infrastructure.persistence;

import com.mauriciotaguchi.smartbudget.domain.model.TransactionType;
import com.mauriciotaguchi.smartbudget.domain.repository.TransactionTotal;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

interface SpringDataTransactionJpaRepository
        extends JpaRepository<TransactionJpaEntity, UUID> {
    Slice<TransactionJpaEntity> findByOwnerIdOrderByOccurredAtDescIdDesc(UUID ownerId, Pageable pageable);

    Slice<TransactionJpaEntity> findByOwnerIdAndTypeOrderByOccurredAtDescIdDesc(
            UUID ownerId, TransactionType type, Pageable pageable);

    @Query("""
            select sum(t.amount) from TransactionJpaEntity t
            where t.ownerId = :ownerId and t.type = :type
              and t.occurredAt >= :startInclusive and t.occurredAt < :endExclusive
            """)
    Optional<BigDecimal> sumByOwnerAndPeriod(@Param("ownerId") UUID ownerId, @Param("type") TransactionType type,
                                            @Param("startInclusive") LocalDateTime startInclusive,
                                            @Param("endExclusive") LocalDateTime endExclusive);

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
