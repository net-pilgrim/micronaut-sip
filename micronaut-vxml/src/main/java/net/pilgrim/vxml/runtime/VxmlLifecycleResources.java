package net.pilgrim.vxml.runtime;

import reactor.core.Disposable;
import reactor.core.publisher.Mono;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Manages scheduled timers and active reactive {@link Disposable} subscriptions for a {@link VxmlSession},
 * ensuring deterministic cancellation and zero leaks upon session termination.
 */
final class VxmlLifecycleResources {

    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean terminated;

    private ScheduledFuture<?> noInputTimer;
    private ScheduledFuture<?> recordingTimer;
    private ScheduledFuture<?> speakerTimer;
    private final ConcurrentMap<String, ScheduledFuture<?>> delayedSendTimers = new ConcurrentHashMap<>();
    private final Set<Disposable> activeDisposables = ConcurrentHashMap.newKeySet();

    VxmlLifecycleResources(ScheduledExecutorService scheduler, AtomicBoolean terminated) {
        this.scheduler = scheduler;
        this.terminated = terminated;
    }

    void scheduleNoInput(Runnable task, long timeoutMs) {
        cancelNoInput();
        if (!terminated.get()) {
            noInputTimer = scheduler.schedule(task, timeoutMs, TimeUnit.MILLISECONDS);
        }
    }

    void cancelNoInput() {
        if (noInputTimer != null) {
            noInputTimer.cancel(false);
            noInputTimer = null;
        }
    }

    void scheduleRecording(Runnable task, long maxtimeMs) {
        cancelRecording();
        if (!terminated.get()) {
            recordingTimer = scheduler.schedule(task, maxtimeMs, TimeUnit.MILLISECONDS);
        }
    }

    void cancelRecording() {
        if (recordingTimer != null) {
            recordingTimer.cancel(false);
            recordingTimer = null;
        }
    }

    void scheduleSpeaker(Runnable task, long maxtimeMs) {
        cancelSpeaker();
        if (!terminated.get()) {
            speakerTimer = scheduler.schedule(task, maxtimeMs, TimeUnit.MILLISECONDS);
        }
    }

    void cancelSpeaker() {
        if (speakerTimer != null) {
            speakerTimer.cancel(false);
            speakerTimer = null;
        }
    }

    void scheduleDelayedSend(String sendId, long delayMs, Runnable task) {
        String key = (sendId != null && !sendId.isBlank()) ? sendId : "send-" + UUID.randomUUID();
        ScheduledFuture<?> prev = delayedSendTimers.remove(key);
        if (prev != null) prev.cancel(false);
        ScheduledFuture<?> future = scheduler.schedule(() -> {
            delayedSendTimers.remove(key);
            task.run();
        }, delayMs, TimeUnit.MILLISECONDS);
        if (terminated.get()) {
            future.cancel(false);
        } else {
            delayedSendTimers.put(key, future);
        }
    }

    void cancelDelayedSend(String sendId) {
        if (sendId != null) {
            ScheduledFuture<?> future = delayedSendTimers.remove(sendId);
            if (future != null) future.cancel(false);
        }
    }

    <T> void subscribeTracked(Mono<T> mono, Consumer<T> onNext, Consumer<Throwable> onError) {
        if (mono == null) return;
        AtomicReference<Disposable> ref = new AtomicReference<>();
        Disposable d = mono
                .doFinally(sig -> {
                    Disposable curr = ref.get();
                    if (curr != null) {
                        activeDisposables.remove(curr);
                    }
                })
                .subscribe(onNext, onError);
        ref.set(d);
        if (!d.isDisposed()) {
            activeDisposables.add(d);
            if (terminated.get() && activeDisposables.remove(d)) {
                d.dispose();
            }
        }
    }

    void cancelAll() {
        cancelNoInput();
        cancelRecording();
        cancelSpeaker();
        for (ScheduledFuture<?> future : delayedSendTimers.values()) {
            future.cancel(false);
        }
        delayedSendTimers.clear();
        for (Disposable d : activeDisposables) {
            d.dispose();
        }
        activeDisposables.clear();
    }
}
