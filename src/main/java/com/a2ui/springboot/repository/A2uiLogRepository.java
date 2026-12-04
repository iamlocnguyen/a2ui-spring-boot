package com.a2ui.springboot.repository;

import com.a2ui.springboot.entity.A2uiLog;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface A2uiLogRepository extends JpaRepository<A2uiLog, UUID> {

    Page<A2uiLog> findBySessionIdOrderByCreatedAtDescIdDesc(UUID sessionId, Pageable pageable);

    Page<A2uiLog> findAllByOrderByCreatedAtDescIdDesc(Pageable pageable);
}
