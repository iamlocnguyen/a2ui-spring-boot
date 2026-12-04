package com.a2ui.springboot.entity;

/**
 * Shared validation bounds and defaults for chat and A2UI contracts across layers.
 */
public final class ChatConstraints {

    public static final int MAX_TITLE_LENGTH = 120;
    public static final int MAX_CONTENT_LENGTH = 2000;
    public static final int MAX_IDEMPOTENCY_KEY_LENGTH = 64;
    public static final int MAX_A2UI_DEPTH = 6;
    public static final int MAX_A2UI_NODES = 60;
    public static final int MAX_A2UI_PAYLOAD_BYTES = 16 * 1024;
    public static final int MAX_STATE_KEYS = 16;
    public static final int MAX_STATE_BYTES = 4 * 1024;
    public static final int MAX_PATCH_OPS = 8;
    public static final int MAX_PATCH_BYTES = 4 * 1024;
    public static final int MAX_BIND_MAP_ENTRIES = 8;
    public static final String DEFAULT_SESSION_TITLE = "Phiên chat mới";

    private ChatConstraints() {
    }
}
