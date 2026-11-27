package io.github.tcpprobe.ratelimit;

import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class TokenBucketTest {

    private static final long ONE_SECOND = TimeUnit.SECONDS.toNanos(1);

    @Test
    void startsFullAndRejectsWhenEmpty() {
        long[] now = {0};
        TokenBucket bucket = new TokenBucket(3, 1, ONE_SECOND, () -> now[0]);

        assertThat(bucket.tryAcquire()).isTrue();
        assertThat(bucket.tryAcquire()).isTrue();
        assertThat(bucket.tryAcquire()).isTrue();
        assertThat(bucket.tryAcquire()).isFalse();
        assertThat(bucket.remaining()).isZero();
    }

    @Test
    void refillsOverTime() {
        long[] now = {0};
        TokenBucket bucket = new TokenBucket(2, 1, ONE_SECOND, () -> now[0]);
        bucket.tryAcquire();
        bucket.tryAcquire();
        assertThat(bucket.tryAcquire()).isFalse();

        now[0] += ONE_SECOND;
        assertThat(bucket.tryAcquire()).isTrue();
        assertThat(bucket.tryAcquire()).isFalse();
    }

    @Test
    void refillNeverExceedsCapacity() {
        long[] now = {0};
        TokenBucket bucket = new TokenBucket(5, 5, ONE_SECOND, () -> now[0]);
        bucket.tryAcquire();
        now[0] += TimeUnit.HOURS.toNanos(1);
        assertThat(bucket.remaining()).isEqualTo(5);
    }

    @Test
    void reportsRetryAfterInWholeSeconds() {
        long[] now = {0};
        TokenBucket bucket = new TokenBucket(1, 1, TimeUnit.SECONDS.toNanos(2), () -> now[0]);
        assertThat(bucket.tryAcquire()).isTrue();
        assertThat(bucket.secondsUntilNextToken()).isEqualTo(2);

        now[0] += ONE_SECOND;
        assertThat(bucket.secondsUntilNextToken()).isEqualTo(1);
    }

    @Test
    void multipleTokensPerPeriod() {
        long[] now = {0};
        TokenBucket bucket = new TokenBucket(10, 10, ONE_SECOND, () -> now[0]);
        for (int i = 0; i < 10; i++) {
            assertThat(bucket.tryAcquire()).isTrue();
        }
        assertThat(bucket.tryAcquire()).isFalse();

        now[0] += ONE_SECOND;
        for (int i = 0; i < 10; i++) {
            assertThat(bucket.tryAcquire()).isTrue();
        }
    }
}
