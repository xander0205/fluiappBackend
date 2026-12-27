package com.fluia.shared;

import org.springframework.http.HttpStatus;

/** Error esperado; su mensaje se muestra tal cual a la persona. */
public class ApiException extends RuntimeException {
    private final HttpStatus status;

    public ApiException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus status() { return status; }

    public static ApiException invalid(String message) { return new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, message); }
    public static ApiException conflict(String message) { return new ApiException(HttpStatus.CONFLICT, message); }
    public static ApiException notFound(String what) { return new ApiException(HttpStatus.NOT_FOUND, "No encontramos " + what); }
    public static ApiException forbidden(String message) { return new ApiException(HttpStatus.FORBIDDEN, message); }
}
