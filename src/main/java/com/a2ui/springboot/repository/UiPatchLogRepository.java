package com.a2ui.springboot.repository;

import com.a2ui.springboot.entity.UiPatchLog;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface UiPatchLogRepository extends JpaRepository<UiPatchLog, UUID> {

    Optional<UiPatchLog> findBySurfaceMessageIdAndClientRequestId(UUID surfaceMessageId, String clientRequestId);

    List<UiPatchLog> findBySurfaceMessageIdAndFromRevisionGreaterThanEqualOrderByToRevisionAsc(
            UUID surfaceMessageId,
            long minFromRevision
    );
}
