package com.a2ui.springboot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.a2ui.springboot.dto.ChatMessageResponse;
import com.a2ui.springboot.dto.ChatSessionResponse;
import com.a2ui.springboot.entity.ChatSessionAlreadyClosedException;
import com.a2ui.springboot.service.ChatSessionNotFoundException;
import com.a2ui.springboot.entity.ChatSessionStatus;
import com.a2ui.springboot.entity.ChatMessage;
import com.a2ui.springboot.entity.ChatSession;
import com.a2ui.springboot.repository.ChatMessageRepository;
import com.a2ui.springboot.repository.ChatSessionRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

class ChatServiceUnitTest {

    private ChatSessionRepository sessionRepository;
    private ChatMessageRepository messageRepository;
    private Clock clock;
    private ChatSessionService sessionService;
    private ChatMessageService messageService;

    @BeforeEach
    void setUp() {
        sessionRepository = mock(ChatSessionRepository.class);
        messageRepository = mock(ChatMessageRepository.class);
        clock = Clock.fixed(Instant.parse("2026-12-01T05:00:00Z"), ZoneOffset.UTC);

        PlatformTransactionManager txManager = new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {
            }

            @Override
            public void rollback(TransactionStatus status) {
            }
        };

        sessionService = new ChatSessionService(sessionRepository, txManager, clock);
        messageService = new ChatMessageService(sessionRepository, messageRepository, clock);
    }

    @Test
    void openRecoversFromConcurrentDuplicateIdempotencyKey() {
        UUID key = UUID.randomUUID();
        ChatSession winner = ChatSession.open("Winner", key);
        when(sessionRepository.findByClientRequestId(key))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(winner));
        when(sessionRepository.saveAndFlush(any(ChatSession.class)))
                .thenThrow(new DataIntegrityViolationException("duplicate key"));

        ChatSessionService.OpenResult result = sessionService.open("  Winner  ", key);
        assertThat(result.created()).isFalse();
        assertThat(result.session().title()).isEqualTo("Winner");
    }

    @Test
    void closeAndSendRejectMissingOrClosedSessionWithoutPersisting() {
        UUID missingId = UUID.randomUUID();
        when(sessionRepository.findById(missingId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> sessionService.close(missingId))
                .isInstanceOf(ChatSessionNotFoundException.class);
        assertThatThrownBy(() -> messageService.send(missingId, "hello"))
                .isInstanceOf(ChatSessionNotFoundException.class);

        UUID closedId = UUID.randomUUID();
        ChatSession closedSession = ChatSession.open("Closed", null);
        closedSession.close(clock.instant());
        when(sessionRepository.findById(closedId)).thenReturn(Optional.of(closedSession));

        assertThatThrownBy(() -> sessionService.close(closedId))
                .isInstanceOf(ChatSessionAlreadyClosedException.class);
        assertThatThrownBy(() -> messageService.send(closedId, "hello"))
                .isInstanceOf(ChatSessionAlreadyClosedException.class);

        verify(messageRepository, never()).saveAndFlush(any(ChatMessage.class));
        verify(sessionRepository, never()).saveAndFlush(any(ChatSession.class));
    }

    @Test
    void closeAndSendReturnMappedDtosWhenOpen() {
        UUID openId = UUID.randomUUID();
        ChatSession openSession = ChatSession.open("Open", null);
        when(sessionRepository.findById(openId)).thenReturn(Optional.of(openSession));
        when(messageRepository.saveAndFlush(any(ChatMessage.class))).thenAnswer(inv -> inv.getArgument(0));
        when(sessionRepository.saveAndFlush(any(ChatSession.class))).thenAnswer(inv -> inv.getArgument(0));

        ChatMessageResponse msg = messageService.send(openId, "  Xin chào  ");
        assertThat(msg.content()).isEqualTo("Xin chào");

        ChatSessionResponse closed = sessionService.close(openId);
        assertThat(closed.status()).isEqualTo(ChatSessionStatus.CLOSED);
        assertThat(closed.closedAt()).isEqualTo(clock.instant());
    }
}
