package com.a2ui.springboot.service;

import java.util.UUID;

/**
 * Per-request mutable holder populated by services during execution for A2UI audit logging.
 */
public final class A2uiLogScope {

    private String phase;
    private UUID userMessageId;
    private UUID resultMessageId;
    private String llmModel;
    private Long llmLatencyMs;
    private Integer responseChars;
    private int retryCount;

    public String getPhase() {
        return phase;
    }

    public void phase(String phase) {
        this.phase = phase;
    }

    public UUID getUserMessageId() {
        return userMessageId;
    }

    public void userMessageId(UUID userMessageId) {
        this.userMessageId = userMessageId;
    }

    public UUID getResultMessageId() {
        return resultMessageId;
    }

    public void resultMessageId(UUID resultMessageId) {
        this.resultMessageId = resultMessageId;
    }

    public String getLlmModel() {
        return llmModel;
    }

    public void llmModel(String llmModel) {
        this.llmModel = llmModel;
    }

    public Long getLlmLatencyMs() {
        return llmLatencyMs;
    }

    public void llmLatencyMs(Long llmLatencyMs) {
        this.llmLatencyMs = llmLatencyMs;
    }

    public Integer getResponseChars() {
        return responseChars;
    }

    public void responseChars(Integer responseChars) {
        this.responseChars = responseChars;
    }

    public int getRetryCount() {
        return retryCount;
    }

    public void retryCount(int retryCount) {
        this.retryCount = retryCount;
    }
}
