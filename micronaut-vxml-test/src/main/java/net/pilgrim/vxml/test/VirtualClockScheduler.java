package net.pilgrim.vxml.test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Deterministic virtual {@link Clock} and {@link ScheduledExecutorService} for VoiceXML testing.
 * Tasks fire in strict chronological order as virtual time advances, including tasks scheduled
 * dynamically by earlier tasks (such as 20 ms audio frames or chained timers).
 */
public final class VirtualClockScheduler extends AbstractExecutorService implements ScheduledExecutorService {

    private final Instant startInstant;
    private final ZoneId zone;
    private final AtomicLong seq = new AtomicLong();
    private final PriorityQueue<Task> queue = new PriorityQueue<>(
            Comparator.comparingLong((Task t) -> t.runAtMillis).thenComparingLong(t -> t.sequence));

    private long currentMillis;
    private volatile boolean shutdown = false;

    public VirtualClockScheduler() {
        this(Instant.parse("2026-01-01T00:00:00Z"), ZoneId.of("UTC"));
    }

    public VirtualClockScheduler(Instant startInstant, ZoneId zone) {
        this.startInstant = startInstant;
        this.zone = zone;
        this.currentMillis = startInstant.toEpochMilli();
    }

    public Clock clock() {
        return new Clock() {
            @Override public ZoneId getZone() { return zone; }
            @Override public Clock withZone(ZoneId z) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(currentMillis); }
            @Override public long millis() { return currentMillis; }
        };
    }

    public long nowMillis() {
        return currentMillis;
    }

    public long elapsedMillis() {
        return currentMillis - startInstant.toEpochMilli();
    }

    public Duration elapsed() {
        return Duration.ofMillis(elapsedMillis());
    }

    public Instant startInstant() {
        return startInstant;
    }

    public void advance(Duration duration) {
        if (duration == null || duration.isNegative()) {
            throw new IllegalArgumentException("Duration must be non-negative");
        }
        advanceMillis(duration.toMillis());
    }

    public void advanceMillis(long deltaMillis) {
        if (deltaMillis < 0) {
            throw new IllegalArgumentException("deltaMillis must be non-negative");
        }
        long targetMillis = currentMillis + deltaMillis;
        while (true) {
            Task next;
            synchronized (queue) {
                while (!queue.isEmpty() && queue.peek().cancelled) {
                    queue.poll();
                }
                if (queue.isEmpty() || queue.peek().runAtMillis > targetMillis) {
                    break;
                }
                next = queue.poll();
            }
            currentMillis = Math.max(currentMillis, next.runAtMillis);
            if (!next.cancelled) {
                next.done = true;
                next.command.run();
            }
        }
        currentMillis = targetMillis;
    }

    @Override
    public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
        long delayMs = Math.max(0L, unit.toMillis(delay));
        Task task = new Task(command, currentMillis + delayMs, seq.incrementAndGet());
        synchronized (queue) {
            queue.add(task);
        }
        return task;
    }

    @Override
    public <V> ScheduledFuture<V> schedule(Callable<V> callable, long delay, TimeUnit unit) {
        throw new UnsupportedOperationException("Callable scheduling is not needed for VXML tests");
    }

    @Override
    public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit) {
        throw new UnsupportedOperationException("Fixed-rate scheduling is not needed for VXML tests");
    }

    @Override
    public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay, TimeUnit unit) {
        throw new UnsupportedOperationException("Fixed-delay scheduling is not needed for VXML tests");
    }

    @Override public void shutdown() { shutdown = true; }
    @Override public List<Runnable> shutdownNow() { shutdown = true; synchronized (queue) { queue.clear(); } return List.of(); }
    @Override public boolean isShutdown() { return shutdown; }
    @Override public boolean isTerminated() { return shutdown; }
    @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return shutdown; }
    @Override public void execute(Runnable command) { command.run(); }

    private final class Task implements ScheduledFuture<Object> {
        final Runnable command;
        final long runAtMillis;
        final long sequence;
        volatile boolean cancelled = false;
        volatile boolean done = false;

        Task(Runnable command, long runAtMillis, long sequence) {
            this.command = command;
            this.runAtMillis = runAtMillis;
            this.sequence = sequence;
        }

        @Override
        public long getDelay(TimeUnit unit) {
            return unit.convert(runAtMillis - currentMillis, TimeUnit.MILLISECONDS);
        }

        @Override
        public int compareTo(Delayed other) {
            return Long.compare(getDelay(TimeUnit.MILLISECONDS), other.getDelay(TimeUnit.MILLISECONDS));
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            cancelled = true;
            synchronized (queue) {
                queue.remove(this);
            }
            return true;
        }

        @Override public boolean isCancelled() { return cancelled; }
        @Override public boolean isDone() { return done || cancelled; }
        @Override public Object get() { return null; }
        @Override public Object get(long timeout, TimeUnit unit) { return null; }
    }
}
