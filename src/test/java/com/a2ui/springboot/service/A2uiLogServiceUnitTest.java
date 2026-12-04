package com.a2ui.springboot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.a2ui.springboot.entity.A2uiLog;
import com.a2ui.springboot.entity.A2uiLogOperation;
import com.a2ui.springboot.entity.A2uiLogStatus;
import com.a2ui.springboot.repository.A2uiLogRepository;
import com.a2ui.springboot.repository.ChatSessionRepository;
import com.a2ui.springboot.service.LlmException.ErrorCode;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

class A2uiLogServiceUnitTest {

    private final Clock clock = Clock.fixed(Instant.parse("2026-12-03T08:45:00Z"), ZoneOffset.UTC);

    private A2uiLogRepository logRepo;
    private ChatSessionRepository sessionRepo;
    private PlatformTransactionManager txManager;
    private A2uiLogService logService;

    @BeforeEach
    void setUp() {
        logRepo = mock(A2uiLogRepository.class);
        sessionRepo = mock(ChatSessionRepository.class);
        txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

        LlmClientConfig llmConfig = new LlmClientConfig(
                "https://api.openai.com/v1",
                "my-super-secret-api-key-999",
                "gpt-4o-mini",
                45,
                1500
        );
        logService = new A2uiLogService(logRepo, sessionRepo, txManager, clock, llmConfig);
    }

    @Test
    void recordsSuccessLogInRequiresNewTransaction() {
        UUID sid = UUID.randomUUID();
        UUID uid = UUID.randomUUID();
        UUID aid = UUID.randomUUID();

        String result = logService.run(
                A2uiLogOperation.GENERATE_UI,
                sid,
                null,
                "idem-1",
                42,
                scope -> {
                    scope.phase("TX2");
                    scope.userMessageId(uid);
                    scope.resultMessageId(aid);
                    scope.llmLatencyMs(320L);
                    scope.responseChars(180);
                    scope.retryCount(1);
                    return "ok";
                }
        );

        assertThat(result).isEqualTo("ok");

        ArgumentCaptor<TransactionDefinition> txCap = ArgumentCaptor.forClass(TransactionDefinition.class);
        verify(txManager).getTransaction(txCap.capture());
        assertThat(txCap.getValue().getPropagationBehavior())
                .isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        ArgumentCaptor<A2uiLog> logCap = ArgumentCaptor.forClass(A2uiLog.class);
        verify(logRepo).save(logCap.capture());
        A2uiLog saved = logCap.getValue();
        assertThat(saved.getOperation()).isEqualTo(A2uiLogOperation.GENERATE_UI);
        assertThat(saved.getStatus()).isEqualTo(A2uiLogStatus.SUCCESS);
        assertThat(saved.getSessionId()).isEqualTo(sid);
        assertThat(saved.getUserMessageId()).isEqualTo(uid);
        assertThat(saved.getResultMessageId()).isEqualTo(aid);
        assertThat(saved.getLlmModel()).isEqualTo("gpt-4o-mini");
        assertThat(saved.getRetryCount()).isEqualTo(1);
        assertThat(saved.getLlmLatencyMs()).isEqualTo(320L);
    }

    @Test
    void recordsFailedLogRedactsSecretsAndRethrowsOriginalException() {
        UUID sid = UUID.randomUUID();

        assertThatThrownBy(() -> logService.run(
                A2uiLogOperation.GENERATE_UI,
                sid,
                null,
                "idem-2",
                10,
                scope -> {
                    scope.phase("LLM");
                    throw new LlmException(
                            ErrorCode.UNAVAILABLE,
                            "Upstream failed with my-super-secret-api-key-999 and Bearer tok12345678 and sk-abcdefgh1234"
                    );
                }
        ))
                .isInstanceOf(LlmException.class)
                .extracting(e -> ((LlmException) e).getErrorCode())
                .isEqualTo(ErrorCode.UNAVAILABLE);

        ArgumentCaptor<A2uiLog> logCap = ArgumentCaptor.forClass(A2uiLog.class);
        verify(logRepo).save(logCap.capture());
        A2uiLog saved = logCap.getValue();
        assertThat(saved.getStatus()).isEqualTo(A2uiLogStatus.FAILED);
        assertThat(saved.getErrorCode()).isEqualTo("LLM_UNAVAILABLE");
        assertThat(saved.getPhase()).isEqualTo("LLM");
        assertThat(saved.getErrorDetail())
                .doesNotContain("my-super-secret-api-key-999")
                .doesNotContain("tok12345678")
                .doesNotContain("sk-abcdefgh1234")
                .contains("***");
    }

    @Test
    void doesNotMaskOriginalResultOrErrorWhenLogPersistenceFailsAndTruncatesLongDetail() {
        when(logRepo.save(any())).thenThrow(new RuntimeException("DB disk full"));

        String ok = logService.run(
                A2uiLogOperation.SUBMIT_ACTION,
                UUID.randomUUID(),
                UUID.randomUUID(),
                "idem-3",
                5,
                scope -> "done"
        );
        assertThat(ok).isEqualTo("done");

        String longDetail = logService.sanitizeErrorDetail("A".repeat(700) + "\r\nAIzaSyFakeKey12345");
        assertThat(longDetail).hasSize(A2uiLog.MAX_ERROR_DETAIL_LENGTH);
        assertThat(longDetail).doesNotContain("\r").doesNotContain("\n");

        UUID missingSession = UUID.randomUUID();
        when(sessionRepo.existsById(missingSession)).thenReturn(false);
        assertThatThrownBy(() -> logService.listBySession(missingSession, PageRequest.of(0, 20)))
                .isInstanceOf(ChatSessionNotFoundException.class);
    }
}
