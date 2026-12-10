package com.a2ui.springboot.exception;

public class ResourceNotFoundException extends AppException {

    public ResourceNotFoundException(ErrorCode errorCode) {
        super(errorCode);
    }

    public ResourceNotFoundException(ErrorCode errorCode, String message) {
        super(errorCode, message);
    }

    public static ResourceNotFoundException chatSession() {
        return new ResourceNotFoundException(ErrorCode.SESSION_NOT_FOUND);
    }

    /**
     * Creates a 404 exception when a chat message does not exist or does not belong to the session.
     *
     * @return resource-not-found exception for a chat message
     */
    public static ResourceNotFoundException chatMessage() {
        return new ResourceNotFoundException(ErrorCode.RESOURCE_NOT_FOUND, "Không tìm thấy tin nhắn trong phiên chat");
    }

    /**
     * Creates a 404 exception when a chat message has no attached {@code chat_ui} record.
     *
     * @return resource-not-found exception for a chat UI
     */
    public static ResourceNotFoundException chatUi() {
        return new ResourceNotFoundException(ErrorCode.RESOURCE_NOT_FOUND, "Tin nhắn này chưa có giao diện");
    }

    /**
     * Creates a 404 exception when a chat message has no attached {@code chat_state} record.
     *
     * @return resource-not-found exception for a chat state
     */
    public static ResourceNotFoundException chatState() {
        return new ResourceNotFoundException(ErrorCode.RESOURCE_NOT_FOUND, "Tin nhắn này chưa có trạng thái giao diện");
    }
}
