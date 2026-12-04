package com.a2ui.springboot.service;

public class InvalidUiPatchException extends RuntimeException {

    public InvalidUiPatchException(String message) {
        super(message);
    }

    public InvalidUiPatchException(String message, Throwable cause) {
        super(message, cause);
    }
}
