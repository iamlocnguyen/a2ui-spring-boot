package com.a2ui.springboot.exception;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

@Getter
@RequiredArgsConstructor
public enum ErrorCode {

    SESSION_NOT_FOUND(HttpStatus.NOT_FOUND, "Không tìm thấy phiên chat"),
    SESSION_BUSY(HttpStatus.CONFLICT, "Phiên chat đang xử lý tin nhắn trước đó"),
    RESOURCE_NOT_FOUND(HttpStatus.NOT_FOUND, "Không tìm thấy tài nguyên yêu cầu"),
    INVALID_INPUT(HttpStatus.BAD_REQUEST, "Dữ liệu đầu vào không hợp lệ"),
    VALIDATION_ERROR(HttpStatus.BAD_REQUEST, "Dữ liệu đầu vào chưa đạt yêu cầu"),
    INVALID_PARAMETER(HttpStatus.BAD_REQUEST, "Tham số yêu cầu không hợp lệ"),
    MALFORMED_REQUEST(HttpStatus.BAD_REQUEST, "Định dạng dữ liệu gửi lên không hợp lệ"),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "Phương thức HTTP không được hỗ trợ"),
    UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Định dạng Content-Type không được hỗ trợ"),
    DATA_CONFLICT(HttpStatus.CONFLICT, "Dữ liệu xung đột hoặc vi phạm ràng buộc"),
    VERSION_CONFLICT(HttpStatus.CONFLICT, "Phiên bản dữ liệu đã thay đổi, vui lòng tải lại và thử lại"),
    LLM_NOT_CONFIGURED(HttpStatus.SERVICE_UNAVAILABLE, "Dịch vụ AI chưa được cấu hình"),
    LLM_AUTH_FAILED(HttpStatus.BAD_GATEWAY, "Dịch vụ AI từ chối xác thực"),
    LLM_RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS, "Dịch vụ AI đang quá tải, vui lòng thử lại sau"),
    LLM_UPSTREAM_ERROR(HttpStatus.BAD_GATEWAY, "Dịch vụ AI gặp sự cố, vui lòng thử lại sau"),
    LLM_TIMEOUT(HttpStatus.GATEWAY_TIMEOUT, "Dịch vụ AI phản hồi quá chậm, vui lòng thử lại sau"),
    LLM_BAD_RESPONSE(HttpStatus.BAD_GATEWAY, "Dịch vụ AI trả về dữ liệu không hợp lệ"),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "Đã xảy ra lỗi hệ thống. Vui lòng thử lại sau.");

    private final HttpStatus status;
    private final String defaultMessage;
}
