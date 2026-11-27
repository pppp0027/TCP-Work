package io.github.tcpprobe.common.error;

import org.springframework.http.HttpStatus;

/** Stable machine-readable error codes returned in RFC 9457 problem details. */
public enum ErrorCode {

    INVALID_ARGUMENT(HttpStatus.BAD_REQUEST),
    TASK_NOT_FOUND(HttpStatus.NOT_FOUND),
    RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS),
    CAPACITY_EXCEEDED(HttpStatus.SERVICE_UNAVAILABLE),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR);

    private final HttpStatus status;

    ErrorCode(HttpStatus status) {
        this.status = status;
    }

    public HttpStatus status() {
        return status;
    }
}
