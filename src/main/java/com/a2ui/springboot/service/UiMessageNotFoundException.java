package com.a2ui.springboot.service;

public class UiMessageNotFoundException extends RuntimeException {
    public UiMessageNotFoundException(String message) {
        super(message);
    }
}
