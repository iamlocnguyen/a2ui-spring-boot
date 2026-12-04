package com.a2ui.springboot.service;

public class UiActionAlreadySubmittedException extends RuntimeException {
    public UiActionAlreadySubmittedException(String message) {
        super(message);
    }
}
