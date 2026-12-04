package com.a2ui.springboot.service;

public class InvalidUiActionException extends RuntimeException {
    public InvalidUiActionException(String message) {
        super(message);
    }
}
