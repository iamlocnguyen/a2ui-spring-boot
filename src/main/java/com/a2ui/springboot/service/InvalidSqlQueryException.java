package com.a2ui.springboot.service;

public class InvalidSqlQueryException extends RuntimeException {

    public InvalidSqlQueryException(String message) {
        super(message);
    }
}
