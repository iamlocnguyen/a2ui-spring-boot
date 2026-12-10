package com.a2ui.springboot.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import tools.jackson.databind.JsonNode;

/**
 * Request body for {@code PATCH /api/chat-sessions/{sessionId}/messages/{messageId}/ui}.
 * Applies an ordered list of atomic node operations against the flat {@code nodes} map.
 *
 * @param baseVersion expected current UI version for optimistic locking
 * @param ops non-empty list of UI patch operations ({@code add}, {@code update}, {@code remove}, {@code move})
 */
public record PatchUiRequest(
        @NotNull(message = "baseVersion không được để trống") Long baseVersion,
        @NotEmpty(message = "Danh sách thao tác ops không được để trống") List<@Valid @NotNull UiPatchOp> ops) {

    /**
     * Single atomic operation within a {@link PatchUiRequest}.
     *
     * @param op operation name: {@code update}, {@code add}, {@code remove}, or {@code move}
     * @param targetId existing node ID targeted by {@code update}, {@code remove}, or {@code move}
     * @param parentId container node ID targeted by {@code add} or {@code move}
     * @param index optional 0-based insertion index inside {@code parentId.children} (appends if null)
     * @param props shallow-merged into {@code targetId.props} for {@code update} ({@code null} value deletes key)
     * @param node new node object (must contain {@code id} and {@code type}) for {@code add}
     */
    public record UiPatchOp(
            @NotBlank(message = "Tên thao tác op không được để trống") String op,
            String targetId,
            String parentId,
            Integer index,
            JsonNode props,
            JsonNode node) {
    }
}
