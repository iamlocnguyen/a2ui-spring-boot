package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.MessageResponse;
import com.a2ui.springboot.dto.SendMessageResponse;
import com.a2ui.springboot.dto.SessionResponse;
import com.a2ui.springboot.entity.ChatMessage;
import com.a2ui.springboot.entity.ChatSession;
import com.a2ui.springboot.entity.MessageRole;
import com.a2ui.springboot.exception.AppException;
import com.a2ui.springboot.exception.ErrorCode;
import com.a2ui.springboot.exception.InvalidInputException;
import com.a2ui.springboot.exception.ResourceNotFoundException;
import com.a2ui.springboot.repository.ChatMessageRepository;
import com.a2ui.springboot.repository.ChatSessionRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Service
@RequiredArgsConstructor
public class ChatService {

    private static final String DEFAULT_TITLE = "Phiên chat mới";
    private static final int MAX_TITLE_LENGTH = 120;
    private static final int MAX_CONTENT_LENGTH = 2000;

    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final LlmClient llmClient;
    private final TransactionTemplate transactionTemplate;

    private final Set<UUID> activeSessions = ConcurrentHashMap.newKeySet();

    @Transactional
    public SessionResponse createSession(String rawTitle) {
        String title = normalizeTitle(rawTitle);
        ChatSession saved = sessionRepository.save(
                new ChatSession(UUID.randomUUID(), title, Instant.now()));
        log.info("Created chat session id={} titleLength={}", saved.getId(), saved.getTitle().length());
        return toSessionResponse(saved);
    }

    @Transactional(readOnly = true)
    public List<SessionResponse> listSessions() {
        List<SessionResponse> sessions = sessionRepository.findAllByOrderByCreatedAtDesc()
                .stream()
                .map(ChatService::toSessionResponse)
                .toList();
        log.info("Listed chat sessions count={}", sessions.size());
        return sessions;
    }

    @Transactional
    public void deleteSession(UUID sessionId) {
        requireSession(sessionId);
        messageRepository.deleteBySessionId(sessionId);
        sessionRepository.deleteById(sessionId);
        log.info("Deleted chat session id={}", sessionId);
    }

    @Transactional(readOnly = true)
    public List<MessageResponse> listMessages(UUID sessionId) {
        requireSession(sessionId);
        List<MessageResponse> messages = messageRepository.findBySessionIdOrderByCreatedAtAscIdAsc(sessionId)
                .stream()
                .map(ChatService::toMessageResponse)
                .toList();
        log.info("Listed messages sessionId={} count={}", sessionId, messages.size());
        return messages;
    }

    public SendMessageResponse sendMessage(UUID sessionId, String rawContent) {
        if (sessionId == null) {
            throw ResourceNotFoundException.chatSession();
        }
        String content = normalizeContent(rawContent);
        llmClient.requireConfigured();

        if (!activeSessions.add(sessionId)) {
            throw new AppException(ErrorCode.SESSION_BUSY);
        }

        long startNanos = System.nanoTime();
        log.info("Sending message sessionId={} contentLength={}", sessionId, content.length());
        try {
            // Phase 1 (short transaction): verify session, save user message, read recent history
            Phase1Result phase1 = transactionTemplate.execute(status -> {
                requireSession(sessionId);
                ChatMessage userMessage = messageRepository.save(
                        new ChatMessage(UUID.randomUUID(), sessionId, MessageRole.USER, content, Instant.now()));
                List<ChatMessage> recentDesc = messageRepository.findBySessionIdOrderByCreatedAtDescIdDesc(
                        sessionId, PageRequest.of(0, llmClient.historyLimit()));
                List<ChatMessage> chronological = new ArrayList<>(recentDesc);
                Collections.reverse(chronological);
                return new Phase1Result(userMessage, chronological);
            });

            if (phase1 == null) {
                throw new AppException(ErrorCode.INTERNAL_ERROR);
            }

            // Phase 2 (outside transaction): call LLM without holding a DB connection
            String aiReply = llmClient.complete(sessionId, phase1.chronologicalHistory());

            // Phase 3 (short transaction): lock session row FOR SHARE to avoid orphan AI reply, then save
            ChatMessage aiMessage = transactionTemplate.execute(status -> {
                if (sessionRepository.findByIdForShare(sessionId).isEmpty()) {
                    throw ResourceNotFoundException.chatSession();
                }
                Instant aiCreatedAt = ensureAfter(Instant.now(), phase1.userMessage().getCreatedAt());
                return messageRepository.save(
                        new ChatMessage(UUID.randomUUID(), sessionId, MessageRole.AI, aiReply, aiCreatedAt));
            });

            if (aiMessage == null) {
                throw new AppException(ErrorCode.INTERNAL_ERROR);
            }

            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
            log.info("Completed message exchange sessionId={} userMsgId={} aiMsgId={} replyLength={} elapsedMs={}",
                    sessionId, phase1.userMessage().getId(), aiMessage.getId(), aiReply.length(), elapsedMs);
            return new SendMessageResponse(
                    toMessageResponse(phase1.userMessage()),
                    toMessageResponse(aiMessage));
        } finally {
            activeSessions.remove(sessionId);
        }
    }

    private void requireSession(UUID sessionId) {
        if (sessionId == null || !sessionRepository.existsById(sessionId)) {
            throw ResourceNotFoundException.chatSession();
        }
    }

    private static Instant ensureAfter(Instant candidate, Instant previous) {
        Instant minNext = previous.plusNanos(1_000);
        return candidate.isAfter(minNext) ? candidate : minNext;
    }

    private static String normalizeTitle(String rawTitle) {
        if (rawTitle == null) {
            return DEFAULT_TITLE;
        }
        if (rawTitle.indexOf('\u0000') >= 0) {
            throw new InvalidInputException("Tiêu đề chứa ký tự không hợp lệ");
        }
        String trimmed = rawTitle.trim();
        if (trimmed.isEmpty()) {
            return DEFAULT_TITLE;
        }
        if (trimmed.length() > MAX_TITLE_LENGTH) {
            throw new InvalidInputException("Tiêu đề tối đa " + MAX_TITLE_LENGTH + " ký tự");
        }
        return trimmed;
    }

    private static String normalizeContent(String rawContent) {
        if (rawContent == null) {
            throw new InvalidInputException("Nội dung tin nhắn không được để trống");
        }
        if (rawContent.indexOf('\u0000') >= 0) {
            throw new InvalidInputException("Nội dung tin nhắn chứa ký tự không hợp lệ");
        }
        String trimmed = rawContent.trim();
        if (trimmed.isEmpty()) {
            throw new InvalidInputException("Nội dung tin nhắn không được để trống");
        }
        if (trimmed.length() > MAX_CONTENT_LENGTH) {
            throw new InvalidInputException("Nội dung tin nhắn tối đa " + MAX_CONTENT_LENGTH + " ký tự");
        }
        return trimmed;
    }

    private static SessionResponse toSessionResponse(ChatSession session) {
        return new SessionResponse(session.getId(), session.getTitle(), session.getCreatedAt());
    }

    private static MessageResponse toMessageResponse(ChatMessage message) {
        return new MessageResponse(
                message.getId(),
                message.getSessionId(),
                message.getRole(),
                message.getContent(),
                message.getCreatedAt());
    }

    private record Phase1Result(ChatMessage userMessage, List<ChatMessage> chronologicalHistory) {
    }
}
