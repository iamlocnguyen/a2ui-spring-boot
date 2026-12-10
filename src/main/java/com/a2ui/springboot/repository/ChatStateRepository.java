package com.a2ui.springboot.repository;

import com.a2ui.springboot.entity.ChatState;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * Spring Data JPA repository for {@link ChatState} records keyed by {@code message_id}.
 */
public interface ChatStateRepository extends JpaRepository<ChatState, UUID> {
}
