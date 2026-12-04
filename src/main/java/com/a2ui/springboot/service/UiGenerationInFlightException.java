package com.a2ui.springboot.service;

public class UiGenerationInFlightException extends RuntimeException {
    public UiGenerationInFlightException(String message) {
        super(message);
    }
}
