package com.a2ui.springboot.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * Stores the declarative UI structure (flat adjacency map JSON) attached 1-to-1 to an AI
 * {@link ChatMessage} via shared primary key {@code message_id}.
 */
@Entity
@Table(name = "chat_ui")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ChatUi {

    @Id
    @Column(name = "message_id", nullable = false, updatable = false)
    private UUID messageId;

    @Column(name = "ui_json", nullable = false, columnDefinition = "TEXT")
    private String uiJson;

    @Column(name = "source_db_key", length = 32)
    private String sourceDbKey;

    @Column(name = "source_sql", columnDefinition = "TEXT")
    private String sourceSql;

    @Column(name = "source_bind_key", length = 120)
    private String sourceBindKey;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /**
     * Creates a new UI record for an AI message.
     *
     * @param messageId identifier of the owning AI {@link ChatMessage}
     * @param uiJson validated serialized UI JSON payload
     * @param updatedAt timestamp of creation
     */
    public ChatUi(UUID messageId, String uiJson, Instant updatedAt) {
        this.messageId = messageId;
        this.uiJson = uiJson;
        this.updatedAt = updatedAt;
    }

    /**
     * Attaches optional live SQL query metadata used when saving this UI as a reusable template.
     *
     * @param sourceDbKey user database key ({@code retail}, {@code hr}, or {@code clinic})
     * @param sourceSql validated {@code SELECT} statement
     * @param sourceBindKey state key where query rows are bound (e.g. {@code rows})
     */
    public void attachSourceQuery(String sourceDbKey, String sourceSql, String sourceBindKey) {
        this.sourceDbKey = sourceDbKey;
        this.sourceSql = sourceSql;
        this.sourceBindKey = sourceBindKey;
    }

    /**
     * Replaces the stored UI JSON and updates its modification timestamp.
     *
     * @param newUiJson validated serialized UI JSON payload
     * @param newUpdatedAt timestamp of this update
     */
    public void replaceUi(String newUiJson, Instant newUpdatedAt) {
        this.uiJson = newUiJson;
        this.updatedAt = newUpdatedAt;
    }
}
