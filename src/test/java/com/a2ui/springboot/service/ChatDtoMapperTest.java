package com.a2ui.springboot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.a2ui.springboot.dto.ChatMessageResponse;
import com.a2ui.springboot.dto.ChatSessionResponse;
import com.a2ui.springboot.entity.ChatMessageSender;
import com.a2ui.springboot.entity.ChatSessionStatus;
import com.a2ui.springboot.entity.ChatMessage;
import com.a2ui.springboot.entity.ChatSession;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ChatDtoMapperTest {

    @Test
    void mapsSessionAndMessageEntitiesToDtos() {
        Instant now = Instant.parse("2026-12-01T04:00:00Z");
        ChatSession session = ChatSession.open("Mapped", UUID.randomUUID());
        ChatSessionResponse sessionDto = ChatDtoMapper.toResponse(session);

        assertThat(sessionDto.title()).isEqualTo("Mapped");
        assertThat(sessionDto.status()).isEqualTo(ChatSessionStatus.OPEN);
        assertThat(sessionDto.closedAt()).isNull();

        ChatMessage message = ChatMessage.createUserMessage(session, "Hello", now);
        ChatMessageResponse messageDto = ChatDtoMapper.toResponse(message);

        assertThat(messageDto.sender()).isEqualTo(ChatMessageSender.USER);
        assertThat(messageDto.content()).isEqualTo("Hello");
        assertThat(messageDto.createdAt()).isEqualTo(now);
    }

    @Test
    void rejectsNullEntities() {
        assertThatThrownBy(() -> ChatDtoMapper.toResponse((ChatSession) null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ChatDtoMapper.toResponse((ChatMessage) null))
                .isInstanceOf(NullPointerException.class);
    }
}
