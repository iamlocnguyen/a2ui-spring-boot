package com.a2ui.springboot.exception;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(AppException.class)
    public ResponseEntity<ApiErrorResponse> handleAppException(
            AppException ex,
            HttpServletRequest request) {
        ErrorCode errorCode = ex.getErrorCode();
        log.warn("Application error [{}] on {} {}: {}",
                errorCode.name(), request.getMethod(), request.getRequestURI(), ex.getMessage());
        return buildResponse(errorCode, ex.getMessage(), request, null);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiErrorResponse> handleValidation(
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
    public ResponseEntity<ApiErrorResponse> handleConstraintViolation(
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
    public ResponseEntity<ApiErrorResponse> handleTypeMismatch(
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
    public ResponseEntity<ApiErrorResponse> handleUnreadableMessage(
            HttpMessageNotReadableException ex,
            HttpServletRequest request) {
        log.warn("Unreadable request body on {} {}: {}",
                request.getMethod(), request.getRequestURI(), ex.getMostSpecificCause().getClass().getSimpleName());
        return buildResponse(ErrorCode.MALFORMED_REQUEST, null, request, null);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiErrorResponse> handleMethodNotSupported(
            HttpRequestMethodNotSupportedException ex,
            HttpServletRequest request) {
        log.warn("Method not allowed on {} {}", request.getMethod(), request.getRequestURI());
        return buildResponse(ErrorCode.METHOD_NOT_ALLOWED, null, request, null);
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ApiErrorResponse> handleMediaTypeNotSupported(
            HttpMediaTypeNotSupportedException ex,
            HttpServletRequest request) {
        log.warn("Unsupported media type on {} {}: {}",
                request.getMethod(), request.getRequestURI(), ex.getContentType());
        return buildResponse(ErrorCode.UNSUPPORTED_MEDIA_TYPE, null, request, null);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiErrorResponse> handleNoResourceFound(
            NoResourceFoundException ex,
            HttpServletRequest request) {
        log.warn("No resource found on {} {}", request.getMethod(), request.getRequestURI());
        return buildResponse(ErrorCode.RESOURCE_NOT_FOUND, null, request, null);
    }

    @ExceptionHandler(ObjectOptimisticLockingFailureException.class)
    public ResponseEntity<ApiErrorResponse> handleOptimisticLock(
            ObjectOptimisticLockingFailureException ex,
            HttpServletRequest request) {
        log.warn("Optimistic lock conflict on {} {}", request.getMethod(), request.getRequestURI());
        return buildResponse(ErrorCode.VERSION_CONFLICT, null, request, null);
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ApiErrorResponse> handleDataIntegrity(
            DataIntegrityViolationException ex,
            HttpServletRequest request) {
        log.warn("Data integrity violation on {} {}", request.getMethod(), request.getRequestURI(), ex);
        return buildResponse(ErrorCode.DATA_CONFLICT, null, request, null);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiErrorResponse> handleUnexpected(
            Exception ex,
            HttpServletRequest request) {
        log.error("Unhandled exception on {} {}", request.getMethod(), request.getRequestURI(), ex);
        return buildResponse(ErrorCode.INTERNAL_ERROR, null, request, null);
    }

    private static ResponseEntity<ApiErrorResponse> buildResponse(
            ErrorCode errorCode,
            String message,
            HttpServletRequest request,
            List<ApiErrorResponse.FieldErrorDetail> fieldErrors) {
        ApiErrorResponse body = ApiErrorResponse.of(
                errorCode,
                message,
                request.getRequestURI(),
                fieldErrors);
        return ResponseEntity.status(errorCode.getStatus()).body(body);
    }
}
