package com.a2ui.springboot.service;

import java.util.UUID;

public class ChatSessionNotFoundException extends RuntimeException {

    public ChatSessionNotFoundException(UUID id) {
        super("Chat session not found: " + id);
    }
}
