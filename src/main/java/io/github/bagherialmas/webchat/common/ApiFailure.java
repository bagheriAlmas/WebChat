package io.github.bagherialmas.webchat.common;

import org.springframework.http.HttpStatus;

public final class ApiFailure extends RuntimeException {
    private final HttpStatus status;
    private final String code;

    public ApiFailure(HttpStatus status, String code) {
        super(code);
        this.status = status;
        this.code = code;
    }

    public HttpStatus status() { return status; }
    public String code() { return code; }

    public static ApiFailure missing(String code) { return new ApiFailure(HttpStatus.NOT_FOUND, code); }
    public static ApiFailure invalid(String code) { return new ApiFailure(HttpStatus.BAD_REQUEST, code); }
    public static ApiFailure conflict(String code) { return new ApiFailure(HttpStatus.CONFLICT, code); }
    public static ApiFailure forbidden(String code) { return new ApiFailure(HttpStatus.FORBIDDEN, code); }
    public static ApiFailure unauthorized() { return new ApiFailure(HttpStatus.UNAUTHORIZED, "INVALID_AUTHENTICATION"); }
}
