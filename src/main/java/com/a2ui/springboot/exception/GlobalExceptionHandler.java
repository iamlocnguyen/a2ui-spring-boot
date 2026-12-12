package com.a2ui.springboot.exception;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import tools.jackson.databind.json.JsonMapper;

@Slf4j
@RestControllerAdvice
@RequiredArgsConstructor
public class GlobalExceptionHandler {

    private final JsonMapper jsonMapper;

    @ExceptionHandler(AppException.class)
    public ResponseEntity<?> handleAppException(
            AppException ex,
            HttpServletRequest request) {
        ErrorCode errorCode = ex.getErrorCode();
        log.warn("Application error [{}] on {} {}: {}",
                errorCode.name(), request.getMethod(), request.getRequestURI(), ex.getMessage());
        return buildResponse(errorCode, ex.getMessage(), request, null);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<?> handleValidation(
            MethodArgumentNotValidException ex,
            HttpServletRequest request) {
        List<ApiErrorResponse.FieldErrorDetail> fieldErrors = ex.getBindingResult()
                .getFieldErrors()
                .stream()
                .map(err -> new ApiErrorResponse.FieldErrorDetail(
                        err.getField(),
                        err.getDefaultMessage() != null
                                ? err.getDefaultMessage()
                                : ErrorCode.VALIDATION_ERROR.getDefaultMessage()))
                .toList();

        String topMessage = fieldErrors.isEmpty()
                ? ErrorCode.VALIDATION_ERROR.getDefaultMessage()
                : fieldErrors.getFirst().message();

        log.warn("Validation failed on {} {}: {} field error(s)",
                request.getMethod(), request.getRequestURI(), fieldErrors.size());
        return buildResponse(ErrorCode.VALIDATION_ERROR, topMessage, request, fieldErrors);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<?> handleConstraintViolation(
            ConstraintViolationException ex,
            HttpServletRequest request) {
        List<ApiErrorResponse.FieldErrorDetail> fieldErrors = ex.getConstraintViolations()
                .stream()
                .map(v -> new ApiErrorResponse.FieldErrorDetail(
                        v.getPropertyPath().toString(),
                        v.getMessage()))
                .toList();

        String topMessage = fieldErrors.isEmpty()
                ? ErrorCode.VALIDATION_ERROR.getDefaultMessage()
                : fieldErrors.getFirst().message();

        log.warn("Constraint violation on {} {}: {} error(s)",
                request.getMethod(), request.getRequestURI(), fieldErrors.size());
        return buildResponse(ErrorCode.VALIDATION_ERROR, topMessage, request, fieldErrors);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<?> handleTypeMismatch(
            MethodArgumentTypeMismatchException ex,
            HttpServletRequest request) {
        String paramName = ex.getName();
        String message = (paramName != null && !paramName.isBlank())
                ? "Tham số '" + paramName + "' không đúng định dạng"
                : ErrorCode.INVALID_PARAMETER.getDefaultMessage();

        log.warn("Parameter type mismatch on {} {} for param '{}'",
                request.getMethod(), request.getRequestURI(), paramName);
        return buildResponse(ErrorCode.INVALID_PARAMETER, message, request, null);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<?> handleUnreadableMessage(
            HttpMessageNotReadableException ex,
            HttpServletRequest request) {
        log.warn("Unreadable request body on {} {}: {}",
                request.getMethod(), request.getRequestURI(), ex.getMostSpecificCause().getClass().getSimpleName());
        return buildResponse(ErrorCode.MALFORMED_REQUEST, null, request, null);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<?> handleMethodNotSupported(
            HttpRequestMethodNotSupportedException ex,
            HttpServletRequest request) {
        log.warn("Method not allowed on {} {}", request.getMethod(), request.getRequestURI());
        return buildResponse(ErrorCode.METHOD_NOT_ALLOWED, null, request, null);
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<?> handleMediaTypeNotSupported(
            HttpMediaTypeNotSupportedException ex,
            HttpServletRequest request) {
        log.warn("Unsupported media type on {} {}: {}",
                request.getMethod(), request.getRequestURI(), ex.getContentType());
        return buildResponse(ErrorCode.UNSUPPORTED_MEDIA_TYPE, null, request, null);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<?> handleNoResourceFound(
            NoResourceFoundException ex,
            HttpServletRequest request) {
        log.warn("No resource found on {} {}", request.getMethod(), request.getRequestURI());
        return buildResponse(ErrorCode.RESOURCE_NOT_FOUND, null, request, null);
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<?> handleDataIntegrity(
            DataIntegrityViolationException ex,
            HttpServletRequest request) {
        log.warn("Data integrity violation on {} {}", request.getMethod(), request.getRequestURI(), ex);
        return buildResponse(ErrorCode.DATA_CONFLICT, null, request, null);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<?> handleUnexpected(
            Exception ex,
            HttpServletRequest request) {
        log.error("Unhandled exception on {} {}", request.getMethod(), request.getRequestURI(), ex);
        return buildResponse(ErrorCode.INTERNAL_ERROR, null, request, null);
    }

    private ResponseEntity<?> buildResponse(
            ErrorCode errorCode,
            String message,
            HttpServletRequest request,
            List<ApiErrorResponse.FieldErrorDetail> fieldErrors) {
        ApiErrorResponse body = ApiErrorResponse.of(
                errorCode,
                message,
                request.getRequestURI(),
                fieldErrors);

        // Clear route-level producible media types (e.g. text/event-stream on /messages/stream)
        // so pre-stream 4xx/5xx responses can still be negotiated cleanly.
        request.removeAttribute(HandlerMapping.PRODUCIBLE_MEDIA_TYPES_ATTRIBUTE);

        if (isSseOnlyAccept(request)) {
            String payload = "event: error\ndata: " + jsonMapper.writeValueAsString(body) + "\n\n";
            return ResponseEntity.status(errorCode.getStatus())
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(payload.getBytes(StandardCharsets.UTF_8));
        }

        return ResponseEntity.status(errorCode.getStatus())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    private static boolean isSseOnlyAccept(HttpServletRequest request) {
        String accept = request.getHeader("Accept");
        if (accept == null || accept.isBlank()) {
            return false;
        }
        String lower = accept.toLowerCase();
        return lower.contains("text/event-stream")
                && !lower.contains("application/json")
                && !lower.contains("*/*");
    }
}
