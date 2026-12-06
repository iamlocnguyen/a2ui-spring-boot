package com.a2ui.springboot.service;

public class UnknownDatabaseException extends RuntimeException {

    public UnknownDatabaseException(String dbKey) {
        super("Unknown or invalid database key: " + dbKey);
    }
}
