package com.a2ui.springboot.service;

import java.util.UUID;

public class UiTemplateNotFoundException extends RuntimeException {

    public UiTemplateNotFoundException(UUID id) {
        super("UI template not found: " + id);
    }

    public UiTemplateNotFoundException(String message) {
        super(message);
    }
}
