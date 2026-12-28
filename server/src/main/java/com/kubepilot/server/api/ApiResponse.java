package com.kubepilot.server.api;

public record ApiResponse<T>(String code, String message, T data, ErrorDetail error) {

    public static <T> ApiResponse<T> success(T data) {
        return new ApiResponse<>("success", "Success", data, null);
    }

    public static ApiResponse<Void> error(String code, String message) {
        return new ApiResponse<>(code, message, null, new ErrorDetail(code, message));
    }

    public record ErrorDetail(String code, String message) {
    }
}
