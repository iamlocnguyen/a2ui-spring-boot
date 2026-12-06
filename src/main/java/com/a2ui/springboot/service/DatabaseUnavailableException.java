package com.a2ui.springboot.service;

public class DatabaseUnavailableException extends RuntimeException {

    public DatabaseUnavailableException(String dbKey) {
        super("Database '" + dbKey + "' is currently unavailable");
    }
}
