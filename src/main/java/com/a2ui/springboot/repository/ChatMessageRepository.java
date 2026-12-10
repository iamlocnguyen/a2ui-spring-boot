package com.a2ui.springboot.repository;

import com.a2ui.springboot.entity.ChatMessage;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ChatMessageRepository extends JpaRepository<ChatMessage, UUID> {

    List<ChatMessage> findBySessionIdOrderByCreatedAtAscIdAsc(UUID sessionId);

    void deleteBySessionId(UUID sessionId);
}
