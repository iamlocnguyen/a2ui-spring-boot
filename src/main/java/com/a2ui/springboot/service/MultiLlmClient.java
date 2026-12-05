package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.LlmProviderInfo;
import com.a2ui.springboot.service.LlmException.ErrorCode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/**
 * Multi-provider LLM router supporting explicit provider selection and automatic fallback.
 */
public class MultiLlmClient implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(MultiLlmClient.class);

    public record ProviderSlot(LlmClientConfig config, LlmClient client) {
    }

    private final List<ProviderSlot> slots;
    private final boolean fallbackEnabled;

    public MultiLlmClient(List<ProviderSlot> slots, boolean fallbackEnabled) {
        this.slots = slots == null ? List.of() : List.copyOf(slots);
        this.fallbackEnabled = fallbackEnabled;
    }

    @Override
    public boolean isConfigured() {
        return slots.stream().anyMatch(s -> s.client().isConfigured());
    }

    @Override
    public List<LlmProviderInfo> availableProviders() {
        List<LlmProviderInfo> out = new ArrayList<>(slots.size());
        boolean markedPrimary = false;
        for (ProviderSlot slot : slots) {
            boolean configured = slot.client().isConfigured();
            boolean primary = configured && !markedPrimary;
            if (primary) {
                markedPrimary = true;
            }
            out.add(new LlmProviderInfo(
                    slot.config().id(),
                    slot.config().label(),
                    slot.config().providerType(),
                    slot.config().model(),
                    configured,
                    primary
            ));
        }
        return List.copyOf(out);
    }

    @Override
    public PromptMode promptModeFor(String llmId) {
        ProviderSlot slot = findSlotOrDefault(llmId);
        return slot != null ? slot.config().promptMode() : PromptMode.COMPACT;
    }

    @Override
    public String resolveModelName(String llmId) {
        ProviderSlot slot = findSlotOrDefault(llmId);
        return slot != null ? slot.config().model() : null;
    }

    @Override
    public JsonNode generateA2ui(List<String> recentContext, String prompt, String repairFeedback) {
        return executeWithRouting(slot -> slot.client().generateA2ui(recentContext, prompt, repairFeedback), null);
    }

    @Override
    public JsonNode generateWithPrompts(String systemPrompt, String userPrompt) {
        return executeWithRouting(slot -> slot.client().generateWithPrompts(systemPrompt, userPrompt), null);
    }

    @Override
    public JsonNode generateWithPrompts(String systemPrompt, String userPrompt, Duration timeout) {
        return executeWithRouting(slot -> slot.client().generateWithPrompts(systemPrompt, userPrompt, timeout), null);
    }

    @Override
    public JsonNode generateWithPrompts(String systemPrompt, String userPrompt, Duration timeout, String llmId) {
        return executeWithRouting(slot -> slot.client().generateWithPrompts(systemPrompt, userPrompt, timeout), llmId);
    }

    private JsonNode executeWithRouting(ProviderInvocation invocation, String requestedLlmId) {
        if (requestedLlmId != null && !requestedLlmId.isBlank()) {
            ProviderSlot target = findExactSlot(requestedLlmId.trim());
            if (target == null || !target.client().isConfigured()) {
                throw new LlmException(
                        ErrorCode.NOT_CONFIGURED,
                        "Requested LLM provider is not configured: " + requestedLlmId.trim()
                );
            }
            return invocation.invoke(target);
        }

        List<ProviderSlot> configured = slots.stream()
                .filter(s -> s.client().isConfigured())
                .toList();
        if (configured.isEmpty()) {
            throw new LlmException(ErrorCode.NOT_CONFIGURED, "LLM service is not configured");
        }

        LlmException lastTransient = null;
        for (int i = 0; i < configured.size(); i++) {
            ProviderSlot slot = configured.get(i);
            try {
                return invocation.invoke(slot);
            } catch (LlmException ex) {
                boolean transientError = ex.getErrorCode() == ErrorCode.UNAVAILABLE
                        || ex.getErrorCode() == ErrorCode.TIMEOUT
                        || ex.getErrorCode() == ErrorCode.RATE_LIMITED;
                boolean hasNext = i + 1 < configured.size();
                if (fallbackEnabled && transientError && hasNext) {
                    log.warn(
                            "LLM provider '{}' failed with {}, falling back to next configured provider",
                            slot.config().id(),
                            ex.getErrorCode()
                    );
                    lastTransient = ex;
                    continue;
                }
                throw ex;
            }
        }
        throw lastTransient != null
                ? lastTransient
                : new LlmException(ErrorCode.UNAVAILABLE, "All LLM providers failed");
    }

    private ProviderSlot findExactSlot(String id) {
        for (ProviderSlot slot : slots) {
            if (slot.config().id().equals(id)) {
                return slot;
            }
        }
        return null;
    }

    private ProviderSlot findSlotOrDefault(String llmId) {
        if (llmId != null && !llmId.isBlank()) {
            ProviderSlot exact = findExactSlot(llmId.trim());
            if (exact != null) {
                return exact;
            }
        }
        return slots.stream()
                .filter(s -> s.client().isConfigured())
                .findFirst()
                .orElse(slots.isEmpty() ? null : slots.get(0));
    }

    @FunctionalInterface
    private interface ProviderInvocation {
        JsonNode invoke(ProviderSlot slot);
    }
}
