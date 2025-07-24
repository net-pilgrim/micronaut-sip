package net.pilgrim.vxml;

import net.pilgrim.vxml.ast.VxmlDocument;
import net.pilgrim.vxml.media.VxmlMedia;
import net.pilgrim.vxml.parser.VxmlParser;
import net.pilgrim.vxml.runtime.VxmlSession;
import net.pilgrim.vxml.runtime.VxmlTraceEvent;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

class VxmlSessionObservabilityTest {

    private final VxmlParser parser = new VxmlParser();

    private static class ControllableClock extends Clock {
        private Instant instant;
        private final ZoneId zone;

        ControllableClock(Instant instant) {
            this.instant = instant;
            this.zone = ZoneId.of("UTC");
        }

        void advance(Duration duration) {
            this.instant = this.instant.plus(duration);
        }

        @Override public ZoneId getZone() { return zone; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return instant; }
    }

    private static class VirtualScheduler extends AbstractExecutorService implements ScheduledExecutorService {
        private final ControllableClock clock;
        private final List<ScheduledTask> tasks = new ArrayList<>();

        VirtualScheduler(ControllableClock clock) {
            this.clock = clock;
        }

        void advance(Duration duration) {
            clock.advance(duration);
            long now = clock.millis();
            List<ScheduledTask> due = new ArrayList<>();
            for (ScheduledTask task : new ArrayList<>(tasks)) {
                if (!task.cancelled && task.runAtMillis <= now) {
                    due.add(task);
                    tasks.remove(task);
                }
            }
            due.sort(Comparator.comparingLong(t -> t.runAtMillis));
            for (ScheduledTask task : due) {
                if (!task.cancelled) {
                    task.command.run();
                }
            }
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            ScheduledTask task = new ScheduledTask(command, clock.millis() + unit.toMillis(delay));
            tasks.add(task);
            return task;
        }

        @Override public <V> ScheduledFuture<V> schedule(Callable<V> callable, long delay, TimeUnit unit) { throw new UnsupportedOperationException(); }
        @Override public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit) { throw new UnsupportedOperationException(); }
        @Override public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay, TimeUnit unit) { throw new UnsupportedOperationException(); }
        @Override public void shutdown() {}
        @Override public List<Runnable> shutdownNow() { return List.of(); }
        @Override public boolean isShutdown() { return false; }
        @Override public boolean isTerminated() { return false; }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
        @Override public void execute(Runnable command) { command.run(); }

        private class ScheduledTask implements ScheduledFuture<Object> {
            final Runnable command;
            final long runAtMillis;
            boolean cancelled = false;

            ScheduledTask(Runnable command, long runAtMillis) {
                this.command = command;
                this.runAtMillis = runAtMillis;
            }

            @Override public long getDelay(TimeUnit unit) { return unit.convert(runAtMillis - clock.millis(), TimeUnit.MILLISECONDS); }
            @Override public int compareTo(Delayed o) { return Long.compare(this.runAtMillis, ((ScheduledTask) o).runAtMillis); }
            @Override public boolean cancel(boolean mayInterruptIfRunning) { cancelled = true; tasks.remove(this); return true; }
            @Override public boolean isCancelled() { return cancelled; }
            @Override public boolean isDone() { return cancelled || runAtMillis <= clock.millis(); }
            @Override public Object get() { return null; }
            @Override public Object get(long timeout, TimeUnit unit) { return null; }
        }
    }

    @Test
    void testNoInputTimeoutDrivenByVirtualClockAndScheduler() throws Exception {
        String xml = """
                <vxml version="2.1">
                  <form id="f1">
                    <field name="pin" type="digits?length=4">
                      <prompt timeout="3s">Enter PIN</prompt>
                      <noinput><exit/></noinput>
                    </field>
                  </form>
                </vxml>
                """;
        VxmlDocument doc = parser.parse(xml);
        Instant t0 = Instant.parse("2026-01-01T00:00:00Z");
        ControllableClock clock = new ControllableClock(t0);
        VirtualScheduler scheduler = new VirtualScheduler(clock);
        List<VxmlTraceEvent> events = new ArrayList<>();

        VxmlSession session = new VxmlSession("call-noinput", doc, "inline:noinput",
                null, null, null, null, VxmlMedia.noop(), null, clock, scheduler, events::add);

        session.start();
        assertEquals(VxmlSession.State.WAITING_FOR_INPUT, session.getState());

        scheduler.advance(Duration.ofSeconds(2));
        assertEquals(VxmlSession.State.WAITING_FOR_INPUT, session.getState());

        scheduler.advance(Duration.ofSeconds(1));
        assertEquals(VxmlSession.State.TERMINATED, session.getState());

        VxmlTraceEvent noInput = events.stream()
                .filter(e -> e.type() == VxmlTraceEvent.Type.NO_INPUT)
                .findFirst()
                .orElseThrow();
        assertEquals(t0.plusSeconds(3), noInput.timestamp());
        assertEquals("pin", noInput.attributes().get("field"));
    }

    @Test
    void testRecordMaxTimeAndDurationUseInjectedClock() throws Exception {
        String xml = """
                <vxml version="2.1">
                  <form id="recForm">
                    <record name="msg" beep="false" maxtime="5s">
                      <filled><exit/></filled>
                    </record>
                  </form>
                </vxml>
                """;
        VxmlDocument doc = parser.parse(xml);
        Instant t0 = Instant.parse("2026-01-01T00:00:00Z");
        ControllableClock clock = new ControllableClock(t0);
        VirtualScheduler scheduler = new VirtualScheduler(clock);
        List<VxmlTraceEvent> events = new ArrayList<>();

        VxmlSession session = new VxmlSession("call-rec", doc, "inline:rec",
                null, null, null, null, VxmlMedia.noop(), null, clock, scheduler, events::add);

        session.start();
        assertEquals(VxmlSession.State.RECORDING, session.getState());

        scheduler.advance(Duration.ofSeconds(5));
        assertEquals(VxmlSession.State.TERMINATED, session.getState());
        assertEquals(5000L, session.getDialogScope().get("msg$.duration"));

        VxmlTraceEvent recEnd = events.stream()
                .filter(e -> e.type() == VxmlTraceEvent.Type.RECORD_END)
                .findFirst()
                .orElseThrow();
        assertEquals(t0.plusSeconds(5), recEnd.timestamp());
        assertEquals(5000L, recEnd.attributes().get("durationMs"));
    }

    @Test
    void testTraceListenerCapturesBargeInAndMenuFlowInOrder() throws Exception {
        String xml = """
                <vxml version="2.1">
                  <menu id="main">
                    <prompt bargein="true">Press 1 for Sales</prompt>
                    <choice dtmf="1" next="#sales"/>
                  </menu>
                  <form id="sales">
                    <block><exit/></block>
                  </form>
                </vxml>
                """;
        VxmlDocument doc = parser.parse(xml);
        ControllableClock clock = new ControllableClock(Instant.parse("2026-01-01T00:00:00Z"));
        VirtualScheduler scheduler = new VirtualScheduler(clock);
        List<VxmlTraceEvent> events = new ArrayList<>();

        // Media that stays actively playing until stopped (simulates real-time playback for barge-in)
        VxmlMedia playingMedia = new VxmlMedia() {
            boolean playing = false;
            boolean bargeIn = false;

            @Override
            public void playAudio(byte[] pcmAudio, boolean bargeIn, Runnable onFinished) {
                this.playing = true;
                this.bargeIn = bargeIn;
            }

            @Override public void stopAudio() { this.playing = false; }
            @Override public boolean isAudioPlaying() { return playing; }
            @Override public boolean isBargeInAllowed() { return bargeIn; }
        };

        VxmlSession session = new VxmlSession("call-bargein", doc, "inline:menu",
                null, null, null, null, playingMedia, null, clock, scheduler, events::add);

        session.start();
        assertTrue(playingMedia.isAudioPlaying());

        clock.advance(Duration.ofMillis(250));
        session.onDtmf('1');

        assertFalse(playingMedia.isAudioPlaying());
        assertEquals(VxmlSession.State.TERMINATED, session.getState());

        List<VxmlTraceEvent.Type> types = events.stream().map(VxmlTraceEvent::type).toList();
        List<VxmlTraceEvent.Type> expectedSubsequence = List.of(
                VxmlTraceEvent.Type.SESSION_START,
                VxmlTraceEvent.Type.FORM_ENTER,
                VxmlTraceEvent.Type.FIELD_ENTER,
                VxmlTraceEvent.Type.PROMPT_PLAY,
                VxmlTraceEvent.Type.DTMF_RECEIVED,
                VxmlTraceEvent.Type.BARGE_IN,
                VxmlTraceEvent.Type.GRAMMAR_MATCH,
                VxmlTraceEvent.Type.TRANSITION,
                VxmlTraceEvent.Type.SESSION_TERMINATED
        );
        int idx = 0;
        for (VxmlTraceEvent.Type type : types) {
            if (idx < expectedSubsequence.size() && type == expectedSubsequence.get(idx)) {
                idx++;
            }
        }
        assertEquals(expectedSubsequence.size(), idx, "Expected subsequence " + expectedSubsequence + " in " + types);
    }
}
