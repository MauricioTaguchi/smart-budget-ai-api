package com.mauriciotaguchi.smartbudget.infrastructure.ai;

import com.mauriciotaguchi.smartbudget.infrastructure.persistence.AiInteractionEntity;
import com.mauriciotaguchi.smartbudget.infrastructure.persistence.AiInteractionJpaRepository;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.Objects;

@Service
public class AiAuditService {

    private final AiInteractionJpaRepository repository;
    private final String mode;

    public AiAuditService(AiInteractionJpaRepository repository, Environment environment) {
        this.repository = repository;
        this.mode = environment.matchesProfiles("openai") ? "openai" : "demo";
    }

    @Transactional
    public void success(UUID ownerId, String channel) {
        repository.save(new AiInteractionEntity(ownerId, channel, mode, "SUCCESS", Instant.now()));
    }

    @Transactional
    public void failure(UUID ownerId, String channel) {
        repository.save(new AiInteractionEntity(ownerId, channel, mode, "ERROR", Instant.now()));
    }

    @Transactional(readOnly = true)
    public List<AiAuditView> list(UUID ownerId) {
        Objects.requireNonNull(ownerId, "Proprietário obrigatório.");
        return repository.findTop100ByOwnerIdOrderByCreatedAtDesc(ownerId)
                .stream()
                .map(AiAuditView::from)
                .toList();
    }

    public record AiAuditView(
            Long id,
            String channel,
            String mode,
            String status,
            Instant createdAt
    ) {
        static AiAuditView from(AiInteractionEntity entity) {
            return new AiAuditView(
                    entity.getId(),
                    entity.getChannel(),
                    entity.getMode(),
                    entity.getStatus(),
                    entity.getCreatedAt()
            );
        }
    }
}
