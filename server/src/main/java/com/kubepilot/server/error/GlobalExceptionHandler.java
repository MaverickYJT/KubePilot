package com.kubepilot.server.error;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import com.kubepilot.server.api.ApiResponse;

@RestControllerAdvice
public class GlobalExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private ResponseEntity<ApiResponse<Void>> body(int status, String code, String message) {
        return ResponseEntity.status(status).body(ApiResponse.error(code, message));
    }

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ApiResponse<Void>> handleApiException(ApiException ex) {
        return body(ex.getStatus(), ex.getCode(), ex.getMessage());
    }

    @ExceptionHandler({
            RequestValidationException.class,
            MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class,
            MissingRequestHeaderException.class,
            HttpMessageNotReadableException.class,
            MethodArgumentNotValidException.class,
            BindException.class,
            HandlerMethodValidationException.class
    })
    public ResponseEntity<ApiResponse<Void>> handleValidation(Exception ex) {
        return body(422, "validation_error", "Invalid request parameters");
    }

    @ExceptionHandler(KubernetesRequestException.class)
    public ResponseEntity<ApiResponse<Void>> handleKubernetesRequest(KubernetesRequestException ex) {
        int status = ex.getStatusCode();
        int httpStatus = status >= 400 && status < 600 ? status : 502;
        return body(httpStatus, "kubernetes_error", "Kubernetes API request failed");
    }

    @ExceptionHandler(KubernetesUnavailableException.class)
    public ResponseEntity<ApiResponse<Void>> handleKubernetesUnavailable(KubernetesUnavailableException ex) {
        return body(503, "kubernetes_unavailable", "Kubernetes client could not be initialized");
    }

    @ExceptionHandler(PrometheusUnavailableException.class)
    public ResponseEntity<ApiResponse<Void>> handlePrometheusUnavailable(PrometheusUnavailableException ex) {
        return body(503, "prometheus_unavailable", "Monitoring data source is unavailable");
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodNotAllowed(HttpRequestMethodNotSupportedException ex) {
        return body(405, "http_error", "Method Not Allowed");
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleNotFound(NoResourceFoundException ex) {
        return body(404, "http_error", "Not Found");
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleUnexpected(Exception ex) {
        log.error("Unhandled request exception ({})", ex.getClass().getSimpleName());
        return body(HttpStatus.INTERNAL_SERVER_ERROR.value(), "internal_error", "Internal server error");
    }
}
