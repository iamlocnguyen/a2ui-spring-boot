package com.a2ui.springboot.service;

/**
 * Controls how verbose the A2UI system instruction sent to the LLM is.
 */
public enum PromptMode {
    COMPACT,
    MINIMAL;

    public static PromptMode orDefault(PromptMode mode) {
        return mode == null ? COMPACT : mode;
    }
}
