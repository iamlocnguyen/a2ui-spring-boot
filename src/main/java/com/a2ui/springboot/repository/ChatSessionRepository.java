package com.a2ui.springboot.repository;

import com.a2ui.springboot.entity.ChatSession;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ChatSessionRepository extends JpaRepository<ChatSession, UUID> {

    Optional<ChatSession> findByClientRequestId(UUID clientRequestId);
}
