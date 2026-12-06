package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.GenerateUiResponse;
import com.a2ui.springboot.entity.ChatMessage;
import com.a2ui.springboot.entity.ChatMessageSender;
import com.a2ui.springboot.entity.ChatSession;
import com.a2ui.springboot.entity.SqlQueryRecord;
import com.a2ui.springboot.entity.UiSurface;
import com.a2ui.springboot.repository.ChatMessageRepository;
import com.a2ui.springboot.repository.ChatSessionRepository;
import com.a2ui.springboot.repository.SqlQueryRecordRepository;
import com.a2ui.springboot.repository.UiSurfaceRepository;
import com.a2ui.springboot.service.SqlExecutionService.SqlResultSet;
import com.a2ui.springboot.service.SqlViewAssembler.AssembledSqlSurface;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * Orchestrates 3-phase read-only SQL execution and A2UI Table surface persistence.
 */
@Service
public class SqlQueryService {

    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final UiSurfaceRepository surfaceRepository;
    private final SqlQueryRecordRepository sqlQueryRecordRepository;
    private final TransactionTemplate transactionTemplate;
    private final SqlExecutionService sqlExecutionService;
    private final SqlViewAssembler sqlViewAssembler;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final UserDatabaseRegistry userDatabaseRegistry;

    private final ConcurrentHashMap<UUID, Boolean> inFlightBySession = new ConcurrentHashMap<>();

    public SqlQueryService(
            ChatSessionRepository sessionRepository,
            ChatMessageRepository messageRepository,
            UiSurfaceRepository surfaceRepository,
            SqlQueryRecordRepository sqlQueryRecordRepository,
            TransactionTemplate transactionTemplate,
            SqlExecutionService sqlExecutionService,
            SqlViewAssembler sqlViewAssembler,
            ObjectMapper objectMapper,
            Clock clock
    ) {
        this(sessionRepository, messageRepository, surfaceRepository, sqlQueryRecordRepository,
                transactionTemplate, sqlExecutionService, sqlViewAssembler, objectMapper, clock, null);
    }

    @Autowired
    public SqlQueryService(
            ChatSessionRepository sessionRepository,
            ChatMessageRepository messageRepository,
            UiSurfaceRepository surfaceRepository,
            SqlQueryRecordRepository sqlQueryRecordRepository,
            TransactionTemplate transactionTemplate,
            SqlExecutionService sqlExecutionService,
            SqlViewAssembler sqlViewAssembler,
            ObjectMapper objectMapper,
            Clock clock,
            @Autowired(required = false) UserDatabaseRegistry userDatabaseRegistry
    ) {
        this.sessionRepository = sessionRepository;
        this.messageRepository = messageRepository;
        this.surfaceRepository = surfaceRepository;
        this.sqlQueryRecordRepository = sqlQueryRecordRepository;
        this.transactionTemplate = transactionTemplate;
        this.sqlExecutionService = sqlExecutionService;
        this.sqlViewAssembler = sqlViewAssembler;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.userDatabaseRegistry = userDatabaseRegistry;
    }

    public GenerateUiResponse executeSql(
            UUID sessionId,
            String rawSql,
            String rawTitle,
            String rawIdempotencyKey,
            A2uiLogScope scope
    ) {
        scope.phase("VALIDATE");
        String idempotencyKey = UiGenerationService.validateIdempotencyKey(rawIdempotencyKey);
        String normalizedSql = SqlReadOnlyGuard.validateReadOnlySelect(rawSql);

        if (inFlightBySession.putIfAbsent(sessionId, Boolean.TRUE) != null) {
            throw new UiGenerationInFlightException("A query or generation is already in progress for this session");
        }

        try {
            scope.phase("TX1");
            Phase1Result phase1 = transactionTemplate.execute(
                    status -> executePhase1(sessionId, normalizedSql, idempotencyKey)
            );
            if (phase1 == null) {
                throw new IllegalStateException("Phase 1 transaction returned null");
            }
            scope.userMessageId(phase1.userMessage().getId());
            if (phase1.replayResponse() != null) {
                scope.resultMessageId(phase1.replayResponse().assistantMessage().id());
                return phase1.replayResponse();
            }

            scope.phase("SQL");
            UserDatabaseRegistry.UserDatabase targetDb = userDatabaseRegistry != null
                    ? userDatabaseRegistry.require(phase1.dbKey())
                    : null;
            SqlResultSet rs = sqlExecutionService.executeReadOnly(normalizedSql, targetDb);
            AssembledSqlSurface assembled = sqlViewAssembler.assemble(rs, rawTitle);
            scope.responseChars(assembled.compactJson().length());
            String emptyStateJson = objectMapper.writeValueAsString(Map.of());

            scope.phase("TX2");
            return transactionTemplate.execute(status -> {
                ChatSession session = sessionRepository.findById(sessionId)
                        .orElseThrow(() -> new ChatSessionNotFoundException(sessionId));
                session.assertOpen();

                Instant now = clock.instant();
                ChatMessage assistantMsg = messageRepository.saveAndFlush(
                        ChatMessage.createUiMessage(
                                session,
                                assembled.title(),
                                assembled.compactJson(),
                                now,
                                phase1.userMessage().getId()
                        )
                );
                surfaceRepository.saveAndFlush(
                        UiSurface.createInitial(
                                assistantMsg.getId(),
                                sessionId,
                                assembled.canonicalDocJson(),
                                emptyStateJson,
                                now
                        )
                );
                sqlQueryRecordRepository.saveAndFlush(
                        SqlQueryRecord.create(
                                assistantMsg.getId(),
                                "q1",
                                sessionId,
                                normalizedSql,
                                assembled.title(),
                                now,
                                phase1.dbKey()
                        )
                );
                scope.resultMessageId(assistantMsg.getId());
                return new GenerateUiResponse(
                        ChatDtoMapper.toResponse(phase1.userMessage()),
                        ChatDtoMapper.toUiResponse(assistantMsg, assembled.compactNode(), 0L, Map.of())
                );
            });
        } finally {
            inFlightBySession.remove(sessionId);
        }
    }

    private Phase1Result executePhase1(UUID sessionId, String sqlText, String idempotencyKey) {
        ChatSession session = sessionRepository.findById(sessionId)
                .orElseThrow(() -> new ChatSessionNotFoundException(sessionId));
        session.assertOpen();

        Optional<ChatMessage> existingUser = messageRepository.findBySession_IdAndClientRequestId(
                sessionId,
                idempotencyKey
        );
        if (existingUser.isPresent()) {
            ChatMessage userMsg = existingUser.get();
            Optional<ChatMessage> existingAssistant = messageRepository
                    .findFirstBySession_IdAndSourceMessageIdAndSender(
                            sessionId,
                            userMsg.getId(),
                            ChatMessageSender.ASSISTANT
                    );
            if (existingAssistant.isPresent()) {
                return new Phase1Result(
                        userMsg,
                        session.getDbKey(),
                        new GenerateUiResponse(
                                ChatDtoMapper.toResponse(userMsg),
                                ChatDtoMapper.toResponse(existingAssistant.get())
                        )
                );
            }
            return new Phase1Result(userMsg, session.getDbKey(), null);
        }

        ChatMessage userMsg = messageRepository.saveAndFlush(
                ChatMessage.createUserMessage(session, sqlText, clock.instant(), idempotencyKey)
        );
        return new Phase1Result(userMsg, session.getDbKey(), null);
    }

    private record Phase1Result(ChatMessage userMessage, String dbKey, GenerateUiResponse replayResponse) {
    }
}
