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
}
