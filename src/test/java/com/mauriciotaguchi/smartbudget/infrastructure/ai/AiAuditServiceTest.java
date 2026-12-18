package com.mauriciotaguchi.smartbudget.infrastructure.ai;

import com.mauriciotaguchi.smartbudget.infrastructure.persistence.AiInteractionEntity;
import com.mauriciotaguchi.smartbudget.infrastructure.persistence.AiInteractionJpaRepository;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.env.MockEnvironment;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class AiAuditServiceTest {

    @ParameterizedTest
    @CsvSource({
            "prod+openai, demo, openai",
            "openai+demo, demo, openai",
            "demo, openai, demo",
            "prod, openai, demo"
    })
    void activeAssistantProfileWinsOverConflictingLegacyMode(String profiles, String configured, String expected) {
        MockEnvironment environment = new MockEnvironment().withProperty("app.ai.mode", configured);
        environment.setActiveProfiles(profiles.split("\\+"));
        var repository = mock(AiInteractionJpaRepository.class);
        var audit = new AiAuditService(repository, environment);
        UUID owner = UUID.randomUUID();

        audit.success(owner, "TEXT");
        audit.failure(owner, "VOICE");

        var events = ArgumentCaptor.forClass(AiInteractionEntity.class);
        verify(repository, times(2)).save(events.capture());
        assertThat(events.getAllValues()).extracting(AiInteractionEntity::getMode).containsExactly(expected, expected);
    }
}
