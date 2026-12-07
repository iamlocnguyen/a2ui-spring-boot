package com.a2ui.springboot.repository;

import com.a2ui.springboot.entity.ChatSession;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ChatSessionRepository extends JpaRepository<ChatSession, UUID> {

    List<ChatSession> findAllByOrderByCreatedAtDesc();

    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("select s from ChatSession s where s.id = :id")
    Optional<ChatSession> findByIdForShare(@Param("id") UUID id);
}
