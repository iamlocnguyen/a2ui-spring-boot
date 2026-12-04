package com.a2ui.springboot.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.a2ui.springboot.entity.ChatSessionAlreadyClosedException;
import com.a2ui.springboot.entity.ChatSessionStatus;
import com.a2ui.springboot.config.JpaConfig;
import com.a2ui.springboot.entity.ChatSession;
import com.a2ui.springboot.repository.ChatSessionRepository;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(JpaConfig.class)
@ActiveProfiles("test")
class ChatSessionDataJpaTest {

    @Autowired
    private ChatSessionRepository repository;

    @Test
    void saveAndAuditFieldsArePopulatedOnPostgres() {
        UUID reqId = UUID.randomUUID();
        ChatSession saved = repository.saveAndFlush(ChatSession.open("Phiên JPA Test", reqId));

        assertThat(saved.getId()).isNotNull();
        assertThat(saved.getTitle()).isEqualTo("Phiên JPA Test");
        assertThat(saved.getStatus()).isEqualTo(ChatSessionStatus.OPEN);
        assertThat(saved.getCreatedAt()).isNotNull();
        assertThat(saved.getUpdatedAt()).isNotNull();
        assertThat(saved.getClosedAt()).isNull();
        assertThat(repository.findByClientRequestId(reqId)).isPresent();
    }

    @Test
    void closeUpdatesStatusClosedAtAndVersion() {
        ChatSession saved = repository.saveAndFlush(ChatSession.open("Phiên cần đóng", null));
        long initialVersion = saved.getVersion();

        Instant closedAt = Instant.parse("2026-11-30T15:00:00Z");
        saved.close(closedAt);
        ChatSession updated = repository.saveAndFlush(saved);

        assertThat(updated.getStatus()).isEqualTo(ChatSessionStatus.CLOSED);
        assertThat(updated.getClosedAt()).isEqualTo(closedAt);
        assertThat(updated.getVersion()).isGreaterThan(initialVersion);

        assertThatThrownBy(() -> updated.close(closedAt))
                .isInstanceOf(ChatSessionAlreadyClosedException.class);
    }

    @Test
    void duplicateClientRequestIdIsRejectedByUniqueConstraint() {
        UUID reqId = UUID.randomUUID();
        repository.saveAndFlush(ChatSession.open("First", reqId));

        assertThatThrownBy(() -> repository.saveAndFlush(ChatSession.open("Second", reqId)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void openRejectsNullAndBlankTitleWithoutPersisting() {
        assertThatThrownBy(() -> ChatSession.open(null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("title must not be blank");
        assertThatThrownBy(() -> ChatSession.open("   ", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("title must not be blank");
        assertThat(repository.count()).isZero();
    }
}
