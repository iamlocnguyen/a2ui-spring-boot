package com.a2ui.springboot.repository;

import com.a2ui.springboot.entity.UiSurface;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface UiSurfaceRepository extends JpaRepository<UiSurface, UUID> {

    Optional<UiSurface> findBySurfaceMessageIdAndSessionId(UUID surfaceMessageId, UUID sessionId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from UiSurface s where s.surfaceMessageId = :surfaceMessageId and s.sessionId = :sessionId")
    Optional<UiSurface> findForUpdate(
            @Param("surfaceMessageId") UUID surfaceMessageId,
            @Param("sessionId") UUID sessionId
    );

    List<UiSurface> findBySessionIdAndSurfaceMessageIdIn(UUID sessionId, Collection<UUID> surfaceMessageIds);

    @Modifying
    @Query(
            value = "INSERT INTO ui_surface (surface_message_id, session_id, revision, version, document, state, updated_at) "
                    + "VALUES (:surfaceMessageId, :sessionId, 0, 0, CAST(:document AS jsonb), CAST(:state AS jsonb), :updatedAt) "
                    + "ON CONFLICT (surface_message_id) DO NOTHING",
            nativeQuery = true
    )
    int insertIfAbsent(
            @Param("surfaceMessageId") UUID surfaceMessageId,
            @Param("sessionId") UUID sessionId,
            @Param("document") String document,
            @Param("state") String state,
            @Param("updatedAt") Instant updatedAt
    );
}
