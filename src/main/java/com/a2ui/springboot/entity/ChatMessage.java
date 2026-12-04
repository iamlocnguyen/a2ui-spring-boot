package com.a2ui.springboot.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(
        name = "chat_message",
        indexes = {
                @Index(name = "ix_chat_message_session_created", columnList = "session_id, created_at ASC, id ASC"),
                @Index(name = "ix_chat_message_source_kind", columnList = "session_id, source_message_id, kind")
        },
        uniqueConstraints = {
                @UniqueConstraint(
                        name = "ux_chat_message_session_client_request",
                        columnNames = {"session_id", "client_request_id"}
                ),
                @UniqueConstraint(
                        name = "ux_chat_message_session_once_lock",
                        columnNames = {"session_id", "once_lock_key"}
                )
        }
)
public class ChatMessage {

    public static final int MAX_CONTENT_LENGTH = ChatConstraints.MAX_CONTENT_LENGTH;

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "session_id", nullable = false, updatable = false)
    private ChatSession session;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false, length = 16)
    private ChatMessageSender sender;

    @Enumerated(EnumType.STRING)
    @Column(
            name = "kind",
            nullable = false,
            updatable = false,
            length = 16,
            columnDefinition = "varchar(16) not null default 'TEXT'"
    )
    private ChatMessageKind kind = ChatMessageKind.TEXT;

    @Column(nullable = false, updatable = false, length = ChatConstraints.MAX_CONTENT_LENGTH)
    private String content;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "payload", updatable = false, columnDefinition = "jsonb")
    private String payload;

    @Column(name = "source_message_id", updatable = false)
    private UUID sourceMessageId;

    @Column(name = "client_request_id", updatable = false, length = ChatConstraints.MAX_IDEMPOTENCY_KEY_LENGTH)
    private String clientRequestId;

    @Column(name = "once_lock_key", updatable = false, length = 128)
    private String onceLockKey;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected ChatMessage() {
    }

    public static ChatMessage createUserMessage(ChatSession session, String content, Instant createdAt) {
        return createUserMessage(session, content, createdAt, null);
    }

    public static ChatMessage createUserMessage(
            ChatSession session,
            String content,
            Instant createdAt,
            String clientRequestId
    ) {
        validateBase(session, content, createdAt);
        ChatMessage message = new ChatMessage();
        message.session = session;
        message.sender = ChatMessageSender.USER;
        message.kind = ChatMessageKind.TEXT;
        message.content = content;
        message.clientRequestId = clientRequestId;
        message.createdAt = createdAt;
        return message;
    }

    public static ChatMessage createUiMessage(
            ChatSession session,
            String fallbackContent,
            String canonicalPayload,
            Instant createdAt,
            UUID sourceMessageId
    ) {
        validateBase(session, fallbackContent, createdAt);
        Objects.requireNonNull(canonicalPayload, "canonicalPayload must not be null");
        Objects.requireNonNull(sourceMessageId, "sourceMessageId must not be null");

        ChatMessage message = new ChatMessage();
        message.session = session;
        message.sender = ChatMessageSender.ASSISTANT;
        message.kind = ChatMessageKind.UI;
        message.content = fallbackContent;
        message.payload = canonicalPayload;
        message.sourceMessageId = sourceMessageId;
        message.createdAt = createdAt;
        return message;
    }

    public static ChatMessage createActionMessage(
            ChatSession session,
            String summaryContent,
            String actionPayload,
            Instant createdAt,
            UUID sourceMessageId,
            String clientRequestId
    ) {
        return createActionMessage(
                session,
                summaryContent,
                actionPayload,
                createdAt,
                sourceMessageId,
                clientRequestId,
                null
        );
    }

    public static ChatMessage createActionMessage(
            ChatSession session,
            String summaryContent,
            String actionPayload,
            Instant createdAt,
            UUID sourceMessageId,
            String clientRequestId,
            String onceLockKey
    ) {
        validateBase(session, summaryContent, createdAt);
        Objects.requireNonNull(actionPayload, "actionPayload must not be null");
        Objects.requireNonNull(sourceMessageId, "sourceMessageId must not be null");

        ChatMessage message = new ChatMessage();
        message.session = session;
        message.sender = ChatMessageSender.USER;
        message.kind = ChatMessageKind.ACTION;
        message.content = summaryContent;
        message.payload = actionPayload;
        message.sourceMessageId = sourceMessageId;
        message.clientRequestId = clientRequestId;
        message.onceLockKey = onceLockKey;
        message.createdAt = createdAt;
        return message;
    }

    private static void validateBase(ChatSession session, String content, Instant createdAt) {
        Objects.requireNonNull(session, "session must not be null");
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("content must not be blank");
        }
        Objects.requireNonNull(createdAt, "createdAt must not be null");
    }

    public UUID getId() {
        return id;
    }

    public UUID getSessionId() {
        return session != null ? session.getId() : null;
    }

    public ChatMessageSender getSender() {
        return sender;
    }

    public ChatMessageKind getKind() {
        return kind;
    }

    public String getContent() {
        return content;
    }

    public String getPayload() {
        return payload;
    }

    public UUID getSourceMessageId() {
        return sourceMessageId;
    }

    public String getClientRequestId() {
        return clientRequestId;
    }

    public String getOnceLockKey() {
        return onceLockKey;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof ChatMessage other && id != null && id.equals(other.id);
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }
}
