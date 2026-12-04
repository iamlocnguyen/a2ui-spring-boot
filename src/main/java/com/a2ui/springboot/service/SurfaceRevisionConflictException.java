package com.a2ui.springboot.service;

public class SurfaceRevisionConflictException extends RuntimeException {

    private final long currentRevision;

    public SurfaceRevisionConflictException(String message, long currentRevision) {
        super(message);
        this.currentRevision = currentRevision;
    }

    public long getCurrentRevision() {
        return currentRevision;
    }
}
