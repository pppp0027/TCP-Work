package io.github.tcpprobe.web.error;

import io.github.tcpprobe.common.error.BusinessException;
import io.github.tcpprobe.common.error.ErrorCode;
import io.github.tcpprobe.common.error.RateLimitedException;
import io.github.tcpprobe.web.filter.TraceIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Produces RFC 9457 problem details for every failure. Error responses carry a stable
 * {@code code} so clients do not have to parse prose, plus the request's trace id.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private final Clock clock;

    public GlobalExceptionHandler(Clock clock) {
        this.clock = clock;
    }

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ProblemDetail> handleBusiness(BusinessException ex, HttpServletRequest request) {
        ProblemDetail problem = problem(ex.code(), ex.getMessage(), request);
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(ex.code().status());
        if (ex instanceof RateLimitedException rateLimited) {
            problem.setProperty("retryAfterSeconds", rateLimited.retryAfterSeconds());
            builder.header(HttpHeaders.RETRY_AFTER, Long.toString(rateLimited.retryAfterSeconds()));
        }
        return builder.contentType(MediaType.APPLICATION_PROBLEM_JSON).body(problem);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ProblemDetail> handleValidation(MethodArgumentNotValidException ex,
                                                          HttpServletRequest request) {
        ProblemDetail problem = problem(ErrorCode.INVALID_ARGUMENT, "request validation failed", request);
        Map<String, String> errors = new LinkedHashMap<>();
        ex.getBindingResult().getFieldErrors()
                .forEach(error -> errors.putIfAbsent(error.getField(), error.getDefaultMessage()));
        ex.getBindingResult().getGlobalErrors()
                .forEach(error -> errors.putIfAbsent(error.getObjectName(), error.getDefaultMessage()));
        problem.setProperty("errors", errors);
        return ResponseEntity.badRequest()
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ProblemDetail> handleConstraintViolation(ConstraintViolationException ex,
                                                                   HttpServletRequest request) {
        ProblemDetail problem = problem(ErrorCode.INVALID_ARGUMENT, ex.getMessage(), request);
        return ResponseEntity.badRequest()
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ProblemDetail> handleUnreadable(HttpMessageNotReadableException ex,
                                                          HttpServletRequest request) {
        ProblemDetail problem = problem(ErrorCode.INVALID_ARGUMENT, "malformed request body", request);
        return ResponseEntity.badRequest()
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    /**
     * Catch-all. Spring's own {@link ErrorResponse} exceptions (404, 405, 415, ...)
     * keep their status; everything else becomes a 500 without leaking internals.
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handleUnexpected(Exception ex, HttpServletRequest request) {
        if (ex instanceof ErrorResponse errorResponse) {
            HttpStatusCode status = errorResponse.getStatusCode();
            ProblemDetail problem = ProblemDetail.forStatus(status);
            problem.setTitle("HTTP_" + status.value());
            problem.setDetail(ex.getMessage());
            decorate(problem, request);
            if (status.is4xxClientError()) {
                log.debug("request rejected with {}: {}", status.value(), ex.getMessage());
            } else {
                log.error("request failed with {}", status.value(), ex);
            }
            return ResponseEntity.status(status)
                    .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                    .body(problem);
        }
        log.error("unhandled exception for {} {}", request.getMethod(), request.getRequestURI(), ex);
        ProblemDetail problem = problem(ErrorCode.INTERNAL_ERROR, "internal server error", request);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    private ProblemDetail problem(ErrorCode code, String detail, HttpServletRequest request) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(code.status(), detail);
        problem.setTitle(code.name());
        problem.setProperty("code", code.name());
        decorate(problem, request);
        return problem;
    }

    private void decorate(ProblemDetail problem, HttpServletRequest request) {
        problem.setProperty("traceId", MDC.get(TraceIdFilter.MDC_KEY));
        problem.setProperty("path", request.getRequestURI());
        problem.setProperty("timestamp", clock.instant().toString());
    }
}
