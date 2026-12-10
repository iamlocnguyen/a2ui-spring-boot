package com.a2ui.springboot.repository;

import com.a2ui.springboot.entity.ChatUi;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * Spring Data JPA repository for {@link ChatUi} records keyed by {@code message_id}.
 */
public interface ChatUiRepository extends JpaRepository<ChatUi, UUID> {

    /**
     * Returns the set of message IDs in a session that have an attached {@link ChatUi}.
     * Fetches only UUIDs to avoid loading large JSON payloads when listing chat history.
     *
     * @param sessionId identifier of the chat session
     * @return set of message IDs possessing a {@link ChatUi} record
     */
    @Query("select u.messageId from ChatUi u where u.messageId in "
            + "(select m.id from ChatMessage m where m.sessionId = :sessionId)")
    Set<UUID> findMessageIdsBySessionId(@Param("sessionId") UUID sessionId);

    /**
     * Returns the most recent {@link ChatUi} entries in a session ordered by owning message time.
     *
     * @param sessionId identifier of the chat session
     * @param pageable page request (typically size 1 to fetch only the latest UI)
     * @return latest {@link ChatUi} list (empty if the session has no UI yet)
     */
    @Query("select u from ChatUi u, ChatMessage m "
            + "where m.id = u.messageId and m.sessionId = :sessionId "
            + "order by m.createdAt desc, m.id desc")
    List<ChatUi> findLatestBySessionId(@Param("sessionId") UUID sessionId, Pageable pageable);
}
