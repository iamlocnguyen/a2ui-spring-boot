package com.a2ui.springboot.entity;

import com.a2ui.springboot.entity.ChatConstraints;
import com.a2ui.springboot.entity.ChatSessionAlreadyClosedException;
import com.a2ui.springboot.entity.ChatSessionStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

@Entity
@Table(
        name = "chat_session",
        indexes = {
                @Index(name = "ix_chat_session_created", columnList = "created_at DESC, id DESC")
        }
)
@EntityListeners(AuditingEntityListener.class)
public class ChatSession {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(nullable = false, length = ChatConstraints.MAX_TITLE_LENGTH)
    private String title;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private ChatSessionStatus status;

    @Column(name = "client_request_id", updatable = false, unique = true)
    private UUID clientRequestId;

    @Column(name = "db_key", nullable = false, updatable = false, length = 32, columnDefinition = "varchar(32) not null default 'dev'")
    private String dbKey = "dev";

    @Version
    @Column(nullable = false)
    private long version;

    @CreatedDate
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @LastModifiedDate
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "closed_at")
    private Instant closedAt;

    protected ChatSession() {
    }

    public static ChatSession open(String title, UUID clientRequestId) {
        return open(title, clientRequestId, "dev");
    }

    public static ChatSession open(String title, UUID clientRequestId, String dbKey) {
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("title must not be blank");
        }
        String effectiveDbKey = (dbKey == null || dbKey.isBlank()) ? "dev" : dbKey.strip();
        ChatSession session = new ChatSession();
        session.title = title;
        session.status = ChatSessionStatus.OPEN;
        session.clientRequestId = clientRequestId;
        session.dbKey = effectiveDbKey;
        return session;
    }

    public void assertOpen() {
        if (this.status != ChatSessionStatus.OPEN) {
            throw new ChatSessionAlreadyClosedException(this.id);
        }
    }

    public void close(Instant now) {
        assertOpen();
        this.status = ChatSessionStatus.CLOSED;
        this.closedAt = now;
    }

    public UUID getId() {
        return id;
    }

    public String getTitle() {
        return title;
    }

    public ChatSessionStatus getStatus() {
        return status;
    }

    public UUID getClientRequestId() {
        return clientRequestId;
    }

    public String getDbKey() {
        return dbKey;
    }

    public long getVersion() {
        return version;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public Instant getClosedAt() {
        return closedAt;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof ChatSession other && id != null && id.equals(other.id);
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }
}
