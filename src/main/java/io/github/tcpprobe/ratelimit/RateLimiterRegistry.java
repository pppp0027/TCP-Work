package io.github.tcpprobe.ratelimit;

import io.github.tcpprobe.config.RateLimitProperties;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * LRU-bounded collection of per-client token buckets. Using an access-ordered
 * {@link LinkedHashMap} keeps memory bounded without a cleanup thread; the least
 * recently used client is evicted when {@code ratelimit.max-keys} is exceeded.
 */
@Component
public class RateLimiterRegistry {

    private final RateLimitProperties properties;
    private final Map<String, TokenBucket> buckets;

    public RateLimiterRegistry(RateLimitProperties properties) {
        this.properties = properties;
        this.buckets = Collections.synchronizedMap(new LinkedHashMap<>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, TokenBucket> eldest) {
                return size() > RateLimiterRegistry.this.properties.maxKeys();
            }
        });
    }

    public TokenBucket bucketFor(String key) {
        TokenBucket existing = buckets.get(key);
        if (existing != null) {
            return existing;
        }
        return buckets.computeIfAbsent(key, ignored -> new TokenBucket(
                properties.capacity(),
                properties.refillTokens(),
                properties.refillPeriod().toNanos()));
    }

    public int size() {
        return buckets.size();
    }
}
