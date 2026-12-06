package com.a2ui.springboot.service;

public class DatabaseMismatchException extends RuntimeException {

    public DatabaseMismatchException(String expectedDbKey, String actualDbKey) {
        super("Database key mismatch: expected '" + expectedDbKey + "' but got '" + actualDbKey + "'");
    }
}
