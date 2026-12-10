package com.a2ui.springboot.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * Stores the declarative UI structure (flat adjacency map JSON) attached 1-to-1 to an AI
 * {@link ChatMessage} via shared primary key {@code message_id}.
 *
 * <p>Uses optimistic locking ({@link Version}) independently from {@link ChatState} so layout
 * edits never conflict with or rewrite live user state updates.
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

    // Boxed Long stays null on new entities so Spring Data save() reliably chooses persist(),
    // while Hibernate initializes it to 0L on insert and increments it on every update.
    @Version
    @Column(nullable = false)
    private Long version;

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
