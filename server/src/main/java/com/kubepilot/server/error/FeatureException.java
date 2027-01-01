package com.kubepilot.server.error;

public class FeatureException extends ApiException {
    public FeatureException(int status, String code, String message) {
        super(status, code, message);
    }

    public static FeatureException badRequest(String message) {
        return new FeatureException(422, "validation_error", message);
    }

    public static FeatureException notFound(String message) {
        return new FeatureException(404, "not_found", message);
    }

    public static FeatureException conflict(String message) {
        return new FeatureException(409, "conflict", message);
    }

    public static FeatureException forbidden(String message) {
        return new FeatureException(403, "forbidden", message);
    }
}
