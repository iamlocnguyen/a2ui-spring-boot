package com.a2ui.springboot.service;

public class SqlTimeoutException extends RuntimeException {

    public SqlTimeoutException(String message) {
        super(message);
    }
}
