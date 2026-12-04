package com.a2ui.springboot.repository;

import com.a2ui.springboot.entity.ChatMessage;
import com.a2ui.springboot.entity.ChatMessageKind;
import com.a2ui.springboot.entity.ChatMessageSender;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ChatMessageRepository extends JpaRepository<ChatMessage, UUID> {

    List<ChatMessage> findBySession_IdOrderByCreatedAtAscIdAsc(UUID sessionId);

    Optional<ChatMessage> findBySession_IdAndClientRequestId(UUID sessionId, String clientRequestId);

    Optional<ChatMessage> findFirstBySession_IdAndSourceMessageIdAndSender(
            UUID sessionId,
            UUID sourceMessageId,
            ChatMessageSender sender
    );

    boolean existsBySession_IdAndKindAndSourceMessageId(
            UUID sessionId,
            ChatMessageKind kind,
            UUID sourceMessageId
    );

    boolean existsBySession_IdAndOnceLockKey(UUID sessionId, String onceLockKey);

    @Query("select m.onceLockKey from ChatMessage m where m.session.id = :sessionId and m.sourceMessageId = :surfaceMessageId and m.onceLockKey is not null")
    List<String> findOnceLockKeysBySurface(
            @Param("sessionId") UUID sessionId,
            @Param("surfaceMessageId") UUID surfaceMessageId
    );

    List<ChatMessage> findTop10BySession_IdOrderByCreatedAtDescIdDesc(UUID sessionId);
}
