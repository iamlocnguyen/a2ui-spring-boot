package com.a2ui.springboot.service;

import java.util.function.Consumer;

/**
 * Incremental line-aware state machine that separates prose from a single fenced
 * {@code ```a2ui-yaml ... ```} block across arbitrary chunk boundaries.
 *
 * <p>Only buffers the leading portion of the current line while it remains a valid prefix of the
 * opening fence {@code ```a2ui-yaml}; all non-matching prose (including normal markdown code fences
 * such as {@code ```java}) is flushed immediately to {@code onText}. Shared by both streaming SSE
 * output and synchronous {@link A2uiYamlCodec#splitReply} so streamed prose matches stored text.
 */
public final class FenceSplitter {

    private static final String OPEN_FENCE = "```a2ui-yaml";
    private static final String CLOSE_FENCE = "```";

    private final Consumer<String> onText;
    private final Runnable onBlockStart;
    private final StringBuilder line = new StringBuilder();
    private final StringBuilder block = new StringBuilder();
    private boolean passthrough;
    private boolean inBlock;
    private boolean opened;
    private boolean closed;
    private boolean duplicated;

    /**
     * Creates a splitter emitting prose fragments to {@code onText}.
     *
     * @param onText consumer receiving sanitized prose fragments as soon as they are safe to emit
     */
    public FenceSplitter(Consumer<String> onText) {
        this(onText, () -> {});
    }

    /**
     * Creates a splitter emitting prose fragments and notifying when the YAML block begins.
     *
     * @param onText consumer receiving prose fragments as soon as they cannot be an opening fence
     * @param onBlockStart callback invoked when an {@code ```a2ui-yaml} opening fence is matched
     */
    public FenceSplitter(Consumer<String> onText, Runnable onBlockStart) {
        this.onText = onText;
        this.onBlockStart = onBlockStart;
    }

    /**
     * Feeds the next text chunk from the LLM stream (or full string for batch splitting).
     *
     * @param chunk raw text fragment (may split backticks or newlines arbitrarily)
     */
    public void accept(String chunk) {
        if (chunk == null || chunk.isEmpty()) {
            return;
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < chunk.length(); i++) {
            char c = chunk.charAt(i);
            if (inBlock) {
                line.append(c);
                if (c == '\n') {
                    endBlockLine();
                }
            } else if (passthrough) {
                out.append(c);
                passthrough = c != '\n';
            } else {
                line.append(c);
                if (c == '\n') {
                    if (isOpeningFenceLine(line.toString())) {
                        open();
                    } else {
                        out.append(line);
                    }
                    line.setLength(0);
                } else if (!couldBeFence()) {
                    out.append(line);
                    line.setLength(0);
                    passthrough = true;
                }
            }
        }
        if (!out.isEmpty()) {
            onText.accept(out.toString());
        }
    }

    /**
     * Flushes any buffered trailing line when the stream finishes.
     */
    public void finish() {
        if (inBlock) {
            endBlockLine();
        } else if (isOpeningFenceLine(line.toString())) {
            open();
        } else if (!line.isEmpty()) {
            onText.accept(line.toString());
        }
        line.setLength(0);
    }

    /** Returns {@code true} if at least one {@code ```a2ui-yaml} opening fence was seen. */
    public boolean opened() {
        return opened;
    }

    /** Returns {@code true} if the last opened fence was properly closed with {@code ```}. */
    public boolean closed() {
        return closed;
    }

    /** Returns {@code true} if more than one {@code ```a2ui-yaml} fence appeared in the reply. */
    public boolean duplicated() {
        return duplicated;
    }

    /** Returns {@code true} when exactly one {@code ```a2ui-yaml} fence was opened and closed. */
    public boolean valid() {
        return opened && closed && !duplicated;
    }

    /** Returns the raw YAML content captured inside the fence (without fence lines). */
    public String block() {
        return block.toString();
    }

    private boolean couldBeFence() {
        String stripped = line.toString().stripLeading();
        if (OPEN_FENCE.startsWith(stripped)) {
            return true;
        }
        return stripped.startsWith(OPEN_FENCE) && stripped.substring(OPEN_FENCE.length()).isBlank();
    }

    private static boolean isOpeningFenceLine(String candidate) {
        return candidate.strip().equals(OPEN_FENCE);
    }

    private void open() {
        boolean firstOpen = !opened;
        duplicated |= opened;
        opened = true;
        inBlock = true;
        closed = false;
        if (firstOpen) {
            onBlockStart.run();
        }
    }

    private void endBlockLine() {
        if (line.toString().strip().equals(CLOSE_FENCE)) {
            closed = true;
            inBlock = false;
        } else {
            block.append(line);
        }
        line.setLength(0);
    }
}
