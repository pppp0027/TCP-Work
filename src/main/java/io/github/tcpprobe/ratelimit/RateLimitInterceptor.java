package io.github.tcpprobe.ratelimit;

import io.github.tcpprobe.common.error.RateLimitedException;
import io.github.tcpprobe.config.RateLimitProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Applies the token bucket to {@code /api/**}. The bucket key is the {@code X-API-Key}
 * header when supplied, otherwise the client IP. {@code X-Forwarded-For} is only
 * trusted when explicitly enabled in configuration.
 */
@Component
public class RateLimitInterceptor implements HandlerInterceptor {

    private static final String API_KEY_HEADER = "X-API-Key";
    private static final int MAX_KEY_LENGTH = 128;

    private final RateLimitProperties properties;
    private final RateLimiterRegistry registry;

    public RateLimitInterceptor(RateLimitProperties properties, RateLimiterRegistry registry) {
        this.properties = properties;
        this.registry = registry;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!properties.enabled()) {
            return true;
        }
        TokenBucket bucket = registry.bucketFor(resolveKey(request));
        boolean allowed = bucket.tryAcquire();
        response.setHeader("X-RateLimit-Limit", Integer.toString(properties.capacity()));
        response.setHeader("X-RateLimit-Remaining", Integer.toString(bucket.remaining()));
        if (!allowed) {
            long retryAfterSeconds = bucket.secondsUntilNextToken();
            response.setHeader("Retry-After", Long.toString(retryAfterSeconds));
            throw new RateLimitedException(retryAfterSeconds);
        }
        return true;
    }

    private String resolveKey(HttpServletRequest request) {
        String apiKey = request.getHeader(API_KEY_HEADER);
        if (apiKey != null && !apiKey.isBlank()) {
            String normalized = apiKey.trim();
            if (normalized.length() > MAX_KEY_LENGTH) {
                normalized = normalized.substring(0, MAX_KEY_LENGTH);
            }
            return "key:" + normalized;
        }
        String ip = request.getRemoteAddr();
        if (properties.trustForwardedFor()) {
            String forwardedFor = request.getHeader("X-Forwarded-For");
            if (forwardedFor != null && !forwardedFor.isBlank()) {
                ip = forwardedFor.split(",")[0].trim();
            }
        }
        return "ip:" + ip;
    }
}
