package io.github.tcpprobe.common.error;

/** An expected failure that maps directly to an HTTP status and error code. */
public class BusinessException extends RuntimeException {

    private final ErrorCode code;

    public BusinessException(ErrorCode code, String message) {
        super(message);
        this.code = code;
    }

    public ErrorCode code() {
        return code;
    }
}
