package com.a2ui.springboot.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * Authoritative mutable snapshot (UI document + state layer) for an A2UI surface message.
 */
@Entity
@Table(
        name = "ui_surface",
        indexes = {
                @Index(name = "ix_ui_surface_session_id", columnList = "session_id, surface_message_id")
        }
)
public class UiSurface {

    @Id
    @Column(name = "surface_message_id", nullable = false, updatable = false)
    private UUID surfaceMessageId;

    @Column(name = "session_id", nullable = false, updatable = false)
    private UUID sessionId;

    @Column(nullable = false)
    private long revision = 0L;

    @Version
    @Column(nullable = false)
    private long version = 0L;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "document", nullable = false, columnDefinition = "jsonb")
    private String document;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "state", nullable = false, columnDefinition = "jsonb")
    private String state;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected UiSurface() {
    }

    public static UiSurface createInitial(
            UUID surfaceMessageId,
            UUID sessionId,
            String canonicalDocumentJson,
            String stateJson,
            Instant updatedAt
    ) {
        Objects.requireNonNull(surfaceMessageId, "surfaceMessageId must not be null");
        Objects.requireNonNull(sessionId, "sessionId must not be null");
        Objects.requireNonNull(canonicalDocumentJson, "canonicalDocumentJson must not be null");
        Objects.requireNonNull(stateJson, "stateJson must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");

        UiSurface surface = new UiSurface();
        surface.surfaceMessageId = surfaceMessageId;
        surface.sessionId = sessionId;
        surface.revision = 0L;
        surface.document = canonicalDocumentJson;
        surface.state = stateJson;
        surface.updatedAt = updatedAt;
        return surface;
    }

    public void applyRevision(long nextRevision, String nextDocument, String nextState, Instant updatedAt) {
        if (nextRevision != this.revision + 1) {
            throw new IllegalStateException("Revision must advance monotonically by 1");
        }
        this.revision = nextRevision;
        this.document = Objects.requireNonNull(nextDocument, "nextDocument must not be null");
        this.state = Objects.requireNonNull(nextState, "nextState must not be null");
        this.updatedAt = Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }

    public UUID getSurfaceMessageId() {
        return surfaceMessageId;
    }

    public UUID getSessionId() {
        return sessionId;
    }

    public long getRevision() {
        return revision;
    }

    public long getVersion() {
        return version;
    }

    public String getDocument() {
        return document;
    }

    public String getState() {
        return state;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
