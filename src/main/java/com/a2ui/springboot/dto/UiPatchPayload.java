package com.a2ui.springboot.dto;

import java.util.List;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * Incremental UI patch payload pushed to the client after a validated patch turn is persisted.
 *
 * @param baseMessageId message identifier of the UI snapshot this patch was applied onto
 * @param messageId message identifier of the newly persisted {@code chat_ui} snapshot
 * @param ops ordered list of sanitized React-ready patch operations to apply in sequence
 */
public record UiPatchPayload(
        UUID baseMessageId,
        UUID messageId,
        List<ReactUiPatchOp> ops) {

    /**
     * Single sanitized patch operation consumable directly by the React Native tree patcher.
     *
     * @param op operation kind ({@code add}, {@code upd}, {@code del}, {@code mov})
     * @param parentId target container ID (for {@code add} and {@code mov})
     * @param index optional 0-based insertion index inside {@code parentId.children}
     * @param targetId target node ID (for {@code upd}, {@code del}, {@code mov})
     * @param node sanitized nested {@code ReactUiNode} subtree to insert (for {@code add})
     * @param props sanitized complete {@code props} map replacing the target node's props (for {@code upd})
     * @param bind sanitized bind path (for {@code upd})
     * @param clearBind {@code true} when {@code upd} explicitly cleared {@code bind}
     * @param action sanitized action metadata (for {@code upd})
     * @param clearAction {@code true} when {@code upd} explicitly cleared {@code action}
     */
    public record ReactUiPatchOp(
            String op,
            String parentId,
            Integer index,
            String targetId,
            JsonNode node,
            JsonNode props,
            String bind,
            boolean clearBind,
            JsonNode action,
            boolean clearAction) {
    }
}
