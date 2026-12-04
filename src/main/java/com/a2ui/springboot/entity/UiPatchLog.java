package com.a2ui.springboot.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * Append-only audit and idempotency log for STATE_PATCH and UI_PATCH revisions on a UiSurface.
 */
@Entity
@Table(
        name = "ui_patch_log",
        indexes = {
                @Index(name = "ix_ui_patch_log_surface_rev", columnList = "surface_message_id, to_revision ASC")
        },
        uniqueConstraints = {
                @UniqueConstraint(
                        name = "ux_ui_patch_log_surface_revision",
                        columnNames = {"surface_message_id", "to_revision"}
                ),
                @UniqueConstraint(
                        name = "ux_ui_patch_log_surface_client_req",
                        columnNames = {"surface_message_id", "client_request_id"}
                )
        }
)
public class UiPatchLog {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "surface_message_id", nullable = false, updatable = false)
    private UUID surfaceMessageId;

    @Column(name = "session_id", nullable = false, updatable = false)
    private UUID sessionId;

    @Column(name = "from_revision", nullable = false, updatable = false)
    private long fromRevision;

    @Column(name = "to_revision", nullable = false, updatable = false)
    private long toRevision;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false, length = 24)
    private UiPatchOrigin origin;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "state_patch", columnDefinition = "jsonb", updatable = false)
    private String statePatch;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "ui_patch", columnDefinition = "jsonb", updatable = false)
    private String uiPatch;

    @Column(name = "client_request_id", nullable = false, updatable = false, length = ChatConstraints.MAX_IDEMPOTENCY_KEY_LENGTH)
    private String clientRequestId;

    @Column(name = "source_message_id", updatable = false)
    private UUID sourceMessageId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected UiPatchLog() {
    }

    public static UiPatchLog create(
            UUID surfaceMessageId,
            UUID sessionId,
            long fromRevision,
            long toRevision,
            UiPatchOrigin origin,
            String statePatch,
            String uiPatch,
            String clientRequestId,
            UUID sourceMessageId,
            Instant createdAt
    ) {
        UiPatchLog log = new UiPatchLog();
        log.surfaceMessageId = Objects.requireNonNull(surfaceMessageId, "surfaceMessageId must not be null");
        log.sessionId = Objects.requireNonNull(sessionId, "sessionId must not be null");
        log.fromRevision = fromRevision;
        log.toRevision = toRevision;
        log.origin = Objects.requireNonNull(origin, "origin must not be null");
        log.statePatch = statePatch;
        log.uiPatch = uiPatch;
        log.clientRequestId = Objects.requireNonNull(clientRequestId, "clientRequestId must not be null");
        log.sourceMessageId = sourceMessageId;
        log.createdAt = Objects.requireNonNull(createdAt, "createdAt must not be null");
        return log;
    }

    public UUID getId() {
        return id;
    }

    public UUID getSurfaceMessageId() {
        return surfaceMessageId;
    }

    public UUID getSessionId() {
        return sessionId;
    }

    public long getFromRevision() {
        return fromRevision;
    }

    public long getToRevision() {
        return toRevision;
    }

    public UiPatchOrigin getOrigin() {
        return origin;
    }

    public String getStatePatch() {
        return statePatch;
    }

    public String getUiPatch() {
        return uiPatch;
    }

    public String getClientRequestId() {
        return clientRequestId;
    }

    public UUID getSourceMessageId() {
        return sourceMessageId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
