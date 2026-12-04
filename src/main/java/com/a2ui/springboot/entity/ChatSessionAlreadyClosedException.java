package com.a2ui.springboot.entity;

import java.util.UUID;

public class ChatSessionAlreadyClosedException extends RuntimeException {

    public ChatSessionAlreadyClosedException(UUID id) {
        super("Chat session already closed: " + id);
    }
}
