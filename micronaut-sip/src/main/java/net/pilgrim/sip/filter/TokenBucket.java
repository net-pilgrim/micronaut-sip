package net.pilgrim.sip.filter;

import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Thread-safe token bucket for rate-limiting operations per client IP.
 */
public class TokenBucket {

    private final double capacity;
    private final double refillRatePerSecond;
    private final LongSupplier nanoClock;
    private double tokens;
    private long lastRefillNanos;
    private long lastActivityNanos;

    public TokenBucket(double capacity, double refillRatePerSecond) {
        this(capacity, refillRatePerSecond, System::nanoTime);
    }

    public TokenBucket(double capacity, double refillRatePerSecond, LongSupplier nanoClock) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Capacity must be positive");
        }
        if (refillRatePerSecond <= 0) {
            throw new IllegalArgumentException("Refill rate must be positive");
        }
        this.capacity = capacity;
        this.refillRatePerSecond = refillRatePerSecond;
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
        this.tokens = capacity;
        long now = this.nanoClock.getAsLong();
        this.lastRefillNanos = now;
        this.lastActivityNanos = now;
    }

    /**
     * Attempts to consume a single token.
     *
     * @return true if consumed, false if bucket is exhausted
     */
    public synchronized boolean tryConsume() {
        return tryConsume(1.0);
    }

    /**
     * Attempts to consume the specified number of tokens.
     *
     * @param tokensToConsume tokens requested
     * @return true if consumed, false if bucket has insufficient tokens
     */
    public synchronized boolean tryConsume(double tokensToConsume) {
        long now = refill();
        this.lastActivityNanos = now;
        if (tokens >= tokensToConsume) {
            tokens -= tokensToConsume;
            return true;
        }
        return false;
    }

    private long refill() {
        long now = nanoClock.getAsLong();
        long elapsedNanos = now - lastRefillNanos;
        if (elapsedNanos > 0) {
            double deltaTokens = (elapsedNanos / 1_000_000_000.0) * refillRatePerSecond;
            tokens = Math.min(capacity, tokens + deltaTokens);
            lastRefillNanos = now;
        }
        return now;
    }

    public synchronized double getAvailableTokens() {
        refill();
        return tokens;
    }

    public synchronized long getLastActivityNanos() {
        return lastActivityNanos;
    }

    public synchronized boolean isFull() {
        refill();
        return tokens >= capacity;
    }

    public double getCapacity() {
        return capacity;
    }

    public double getRefillRatePerSecond() {
        return refillRatePerSecond;
    }
}
