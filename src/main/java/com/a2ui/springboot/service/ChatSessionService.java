package com.a2ui.springboot.service;

import com.a2ui.springboot.entity.ChatConstraints;
import com.a2ui.springboot.dto.ChatSessionResponse;
import com.a2ui.springboot.service.ChatSessionNotFoundException;
import com.a2ui.springboot.entity.ChatSession;
import com.a2ui.springboot.repository.ChatSessionRepository;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ChatSessionService {

    public record OpenResult(ChatSessionResponse session, boolean created) {
    }

    public static final String DEFAULT_TITLE = ChatConstraints.DEFAULT_SESSION_TITLE;

    private final ChatSessionRepository repository;
    private final TransactionTemplate tx;
    private final Clock clock;

    public ChatSessionService(
            ChatSessionRepository repository,
            PlatformTransactionManager txManager,
            Clock clock
    ) {
        this.repository = repository;
        this.tx = new TransactionTemplate(txManager);
        this.clock = clock;
    }

    public OpenResult open(String rawTitle, UUID idempotencyKey) {
        String title = (rawTitle == null) ? DEFAULT_TITLE : rawTitle.strip();

        if (idempotencyKey != null) {
            Optional<ChatSession> existing = repository.findByClientRequestId(idempotencyKey);
            if (existing.isPresent()) {
                return new OpenResult(ChatDtoMapper.toResponse(existing.get()), false);
            }
        }

        try {
            ChatSession saved = tx.execute(status ->
                    repository.saveAndFlush(ChatSession.open(title, idempotencyKey)));
            return new OpenResult(ChatDtoMapper.toResponse(saved), true);
        } catch (DataIntegrityViolationException ex) {
            // Concurrent duplicate Idempotency-Key: previous transaction rolled back cleanly;
            // query outside the failed PostgreSQL transaction for the winning row.
            if (idempotencyKey != null) {
                return repository.findByClientRequestId(idempotencyKey)
                        .map(s -> new OpenResult(ChatDtoMapper.toResponse(s), false))
                        .orElseThrow(() -> ex);
            }
            throw ex;
        }
    }

    @Transactional(readOnly = true)
    public Page<ChatSessionResponse> list(int page, int size) {
        PageRequest pageable = PageRequest.of(
                page,
                size,
                Sort.by(Sort.Order.desc("createdAt"), Sort.Order.desc("id"))
        );
        return repository.findAll(pageable).map(ChatDtoMapper::toResponse);
    }

    @Transactional(readOnly = true)
    public ChatSessionResponse get(UUID id) {
        return repository.findById(id)
                .map(ChatDtoMapper::toResponse)
                .orElseThrow(() -> new ChatSessionNotFoundException(id));
    }

    @Transactional
    public ChatSessionResponse close(UUID id) {
        ChatSession session = repository.findById(id)
                .orElseThrow(() -> new ChatSessionNotFoundException(id));
        session.close(clock.instant());
        return ChatDtoMapper.toResponse(repository.saveAndFlush(session));
    }
}
