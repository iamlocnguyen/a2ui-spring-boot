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
 * Stores the dynamic user/application state JSON linked 1-to-1 with {@link ChatUi} via shared
 * primary key {@code message_id}.
 */
@Entity
@Table(name = "chat_state")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ChatState {

    @Id
    @Column(name = "message_id", nullable = false, updatable = false)
    private UUID messageId;

    @Column(name = "state_json", nullable = false, columnDefinition = "TEXT")
    private String stateJson;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /**
     * Creates a new state record paired with a {@link ChatUi} entry.
     *
     * @param messageId shared primary key referencing {@code chat_ui.message_id}
     * @param stateJson validated serialized JSON object representing dynamic state
     * @param updatedAt timestamp of creation
     */
    public ChatState(UUID messageId, String stateJson, Instant updatedAt) {
        this.messageId = messageId;
        this.stateJson = stateJson;
        this.updatedAt = updatedAt;
    }

    /**
     * Replaces the stored state JSON and updates its modification timestamp.
     *
     * @param newStateJson validated serialized JSON object
     * @param newUpdatedAt timestamp of this update
     */
    public void replaceState(String newStateJson, Instant newUpdatedAt) {
        this.stateJson = newStateJson;
        this.updatedAt = newUpdatedAt;
    }
}
