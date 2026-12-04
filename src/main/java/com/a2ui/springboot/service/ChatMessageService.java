package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.ChatMessageResponse;
import com.a2ui.springboot.entity.ChatMessage;
import com.a2ui.springboot.entity.ChatMessageKind;
import com.a2ui.springboot.entity.ChatSession;
import com.a2ui.springboot.entity.UiSurface;
import com.a2ui.springboot.repository.ChatMessageRepository;
import com.a2ui.springboot.repository.ChatSessionRepository;
import com.a2ui.springboot.repository.UiSurfaceRepository;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ChatMessageService {

    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final UiSurfaceRepository surfaceRepository;
    private final UiSurfaceService surfaceService;
    private final Clock clock;

    public ChatMessageService(
            ChatSessionRepository sessionRepository,
            ChatMessageRepository messageRepository,
            Clock clock
    ) {
        this(sessionRepository, messageRepository, null, null, clock);
    }

    @Autowired
    public ChatMessageService(
            ChatSessionRepository sessionRepository,
            ChatMessageRepository messageRepository,
            UiSurfaceRepository surfaceRepository,
            UiSurfaceService surfaceService,
            Clock clock
    ) {
        this.sessionRepository = sessionRepository;
        this.messageRepository = messageRepository;
        this.surfaceRepository = surfaceRepository;
        this.surfaceService = surfaceService;
        this.clock = clock;
    }

    @Transactional
    public ChatMessageResponse send(UUID sessionId, String rawContent) {
        ChatSession session = sessionRepository.findById(sessionId)
                .orElseThrow(() -> new ChatSessionNotFoundException(sessionId));
        session.assertOpen();

        ChatMessage saved = messageRepository.saveAndFlush(
                ChatMessage.createUserMessage(session, rawContent.strip(), clock.instant())
        );
        return ChatDtoMapper.toResponse(saved);
    }

    @Transactional(readOnly = true)
    public List<ChatMessageResponse> list(UUID sessionId) {
        if (!sessionRepository.existsById(sessionId)) {
            throw new ChatSessionNotFoundException(sessionId);
        }
        List<ChatMessage> messages = messageRepository.findBySession_IdOrderByCreatedAtAscIdAsc(sessionId);
        if (surfaceRepository == null || surfaceService == null) {
            return messages.stream().map(ChatDtoMapper::toResponse).toList();
        }

        List<UUID> uiMessageIds = messages.stream()
                .filter(m -> m.getKind() == ChatMessageKind.UI)
                .map(ChatMessage::getId)
                .toList();
        Map<UUID, UiSurface> surfacesById = new HashMap<>();
        if (!uiMessageIds.isEmpty()) {
            for (UiSurface surface : surfaceRepository.findBySessionIdAndSurfaceMessageIdIn(sessionId, uiMessageIds)) {
                surfacesById.put(surface.getSurfaceMessageId(), surface);
            }
        }

        return messages.stream()
                .map(msg -> {
                    if (msg.getKind() == ChatMessageKind.UI) {
                        UiSurface surface = surfacesById.get(msg.getId());
                        if (surface != null) {
                            return ChatDtoMapper.toUiResponse(
                                    msg,
                                    surfaceService.toCompactDocNode(surface),
                                    surface.getRevision(),
                                    surfaceService.parseStateToMap(surface.getState())
                            );
                        }
                    }
                    return ChatDtoMapper.toResponse(msg);
                })
                .toList();
    }
}
