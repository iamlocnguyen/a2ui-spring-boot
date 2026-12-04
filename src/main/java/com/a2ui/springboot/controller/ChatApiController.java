package com.a2ui.springboot.controller;

import com.a2ui.springboot.entity.ChatSessionAlreadyClosedException;
import com.a2ui.springboot.service.ChatSessionNotFoundException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.web.bind.annotation.ExceptionHandler;

/**
 * Maps chat domain and persistence conflicts to HTTP 404/409 locally for chat controllers without leaking details.
 */
abstract class ChatApiController {

    @ExceptionHandler(ChatSessionNotFoundException.class)
    ResponseEntity<Void> handleChatSessionNotFound() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
    }

    @ExceptionHandler({
            ChatSessionAlreadyClosedException.class,
            ObjectOptimisticLockingFailureException.class,
            DataIntegrityViolationException.class
    })
    ResponseEntity<Void> handleChatSessionConflict() {
        return ResponseEntity.status(HttpStatus.CONFLICT).build();
    }
}
