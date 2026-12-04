package com.a2ui.springboot.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.a2ui.springboot.config.JpaConfig;
import com.a2ui.springboot.entity.ChatMessage;
import com.a2ui.springboot.entity.ChatSession;
import com.a2ui.springboot.repository.ChatMessageRepository;
import com.a2ui.springboot.repository.ChatSessionRepository;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(JpaConfig.class)
@ActiveProfiles("test")
class ChatMessageDataJpaTest {

    @Autowired
    private ChatSessionRepository sessionRepository;

    @Autowired
    private ChatMessageRepository messageRepository;

    @Test
    void saveAndFindMessagesOrderedChronologicallyOnPostgres() {
        ChatSession session = sessionRepository.saveAndFlush(ChatSession.open("JPA Message Test", null));
        Instant base = Instant.parse("2026-12-01T04:00:00Z");

        ChatMessage m2 = messageRepository.saveAndFlush(
                ChatMessage.createUserMessage(session, "Hai", base.plusSeconds(1)));
        ChatMessage m1 = messageRepository.saveAndFlush(
                ChatMessage.createUserMessage(session, "Một", base));

        List<ChatMessage> ordered = messageRepository.findBySession_IdOrderByCreatedAtAscIdAsc(session.getId());
        assertThat(ordered).extracting(ChatMessage::getId).containsExactly(m1.getId(), m2.getId());
        assertThat(ordered).extracting(ChatMessage::getContent).containsExactly("Một", "Hai");
    }

    @Test
    void createUserMessageRejectsNullSessionBlankContentOrNullTimestamp() {
        ChatSession session = ChatSession.open("Guard", null);
        Instant now = Instant.parse("2026-12-01T04:00:00Z");

        assertThatThrownBy(() -> ChatMessage.createUserMessage(null, "hi", now))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ChatMessage.createUserMessage(session, "  ", now))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("content must not be blank");
        assertThatThrownBy(() -> ChatMessage.createUserMessage(session, "hi", null))
                .isInstanceOf(NullPointerException.class);
        assertThat(messageRepository.count()).isZero();
    }
}
