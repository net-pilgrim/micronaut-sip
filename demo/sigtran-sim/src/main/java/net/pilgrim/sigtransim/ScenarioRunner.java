package net.pilgrim.sigtransim;

import net.pilgrim.sgw.m3ua.M3uaMessage;
import net.pilgrim.sigtransim.FrameCodec.DecodedFrame;
import net.pilgrim.sigtransim.FrameCodec.OutboundFrame;
import net.pilgrim.sigtransim.SigtranScenario.M3uaType;
import net.pilgrim.sigtransim.SigtranScenario.Step;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Closeable;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Executes YAML-defined SIGTRAN (M3UA/SCCP/TCAP/INAP) scenarios in SERVER (SCP) or CLIENT (SSP) mode
 * over native SCTP or TCP, multiplexing concurrent TCAP dialogues per M3UA association by transaction ID.
 */
public final class ScenarioRunner {

    private static final Logger LOG = LoggerFactory.getLogger(ScenarioRunner.class);
    private static final DecodedFrame EOF_MARKER = new DecodedFrame(null, null, "EOF", 0, 0, 0, 0, null, null);

    private ScenarioRunner() {}

    public record RunResult(
            String scenarioName,
            SigtranScenario.Role role,
            SigtranScenario.Transport transport,
            int completedDialogues,
            int failedDialogues,
            long totalDurationMs,
            double avgDialogueLatencyMs,
            List<String> errors
    ) {
        public boolean isSuccess() {
            return failedDialogues == 0 && errors.isEmpty();
        }
    }

    public static final class RunningServer implements Closeable {
        private final SigtranTransport.Server server;
        private final AtomicBoolean stopFlag;
        private final CompletableFuture<RunResult> future;
        private final ExecutorService executor;

        RunningServer(SigtranTransport.Server server, AtomicBoolean stopFlag,
                      CompletableFuture<RunResult> future, ExecutorService executor) {
            this.server = server;
            this.stopFlag = stopFlag;
            this.future = future;
            this.executor = executor;
        }

        public int localPort() {
            return server.localPort();
        }

        public RunResult await(long timeoutMs) throws Exception {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        }

        public boolean isDone() {
            return future.isDone();
        }

        @Override
        public void close() {
            stopFlag.set(true);
            try { server.close(); } catch (Exception ignored) {}
            try { future.get(2, TimeUnit.SECONDS); } catch (Exception ignored) {}
            executor.shutdownNow();
        }
    }

    private static final class DialogueSession {
        final int seq;
        final Map<String, String> vars;
        final BlockingQueue<DecodedFrame> inbox = new LinkedBlockingQueue<>();
        final Set<String> registeredTxIds = ConcurrentHashMap.newKeySet();

        DialogueSession(int seq, Map<String, String> baseVars) {
            this.seq = seq;
            this.vars = new HashMap<>(baseVars);
            this.vars.put("seq", String.valueOf(seq));
            this.vars.put("seqHex8", String.format("%08x", seq));
        }
    }

    public static RunResult run(SigtranScenario scenario) throws IOException {
        if (scenario.role() == SigtranScenario.Role.CLIENT) {
            return runClient(scenario);
        }
        try (RunningServer srv = startServerAsync(scenario)) {
            try {
                return srv.future.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                srv.close();
                return srv.future.getNow(new RunResult(scenario.name(), scenario.role(), scenario.transport(), 0, 0, 0, 0, List.of()));
            } catch (ExecutionException e) {
                throw new IOException("Server execution failed: " + e.getCause().getMessage(), e.getCause());
            }
        }
    }

    public static RunningServer startServerAsync(SigtranScenario scenario) throws IOException {
        if (scenario.role() != SigtranScenario.Role.SERVER) {
            throw new IllegalArgumentException("startServerAsync requires role=server, got " + scenario.role());
        }
        SigtranTransport.Server server = SigtranTransport.bind(scenario.transport(), scenario.host(), scenario.port());
        AtomicBoolean stop = new AtomicBoolean(false);
        CompletableFuture<RunResult> future = new CompletableFuture<>();
        ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();

        LOG.info("Starting SIGTRAN server '{}' on {}:{} ({})",
                scenario.name(), scenario.host(), server.localPort(), scenario.transport());

        exec.submit(() -> {
            long startNs = System.nanoTime();
            AtomicInteger started = new AtomicInteger();
            AtomicInteger completed = new AtomicInteger();
            AtomicInteger failed = new AtomicInteger();
            AtomicLong totalLatencyNs = new AtomicLong();
            AtomicInteger seqGen = new AtomicInteger(1);
            List<String> errors = Collections.synchronizedList(new ArrayList<>());
            Set<Future<?>> activeConns = ConcurrentHashMap.newKeySet();
            Set<SigtranTransport.Connection> openConns = ConcurrentHashMap.newKeySet();
            int targetRepeat = scenario.repeat();

            try {
                while (!stop.get() && (targetRepeat <= 0 || completed.get() + failed.get() < targetRepeat)) {
                    SigtranTransport.Connection conn;
                    try {
                        conn = server.accept();
                    } catch (IOException e) {
                        if (stop.get()) break;
                        errors.add("Accept failed: " + e.getMessage());
                        break;
                    }
                    LOG.info("Accepted {} connection from {}", scenario.transport(), conn.remoteAddress());
                    openConns.add(conn);

                    Future<?>[] holder = new Future<?>[1];
                    Future<?> task = exec.submit(() -> {
                        try {
                            handleServerConnection(scenario, conn, stop, targetRepeat,
                                    started, completed, failed, totalLatencyNs, seqGen, errors, server, exec);
                        } finally {
                            openConns.remove(conn);
                            if (holder[0] != null) activeConns.remove(holder[0]);
                        }
                    });
                    holder[0] = task;
                    activeConns.add(task);
                }
            } finally {
                stop.set(true);
                try { server.close(); } catch (Exception ignored) {}
                for (SigtranTransport.Connection c : List.copyOf(openConns)) {
                    try { c.close(); } catch (Exception ignored) {}
                }
                for (Future<?> t : List.copyOf(activeConns)) {
                    try { t.get(2, TimeUnit.SECONDS); } catch (Exception ignored) { t.cancel(true); }
                }
                long totalMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
                double avgMs = completed.get() > 0 ? (totalLatencyNs.get() / 1_000_000.0) / completed.get() : 0.0;
                future.complete(new RunResult(scenario.name(), scenario.role(), scenario.transport(),
                        completed.get(), failed.get(), totalMs, avgMs, List.copyOf(errors)));
            }
        });

        return new RunningServer(server, stop, future, exec);
    }

    private static void handleServerConnection(SigtranScenario scenario,
                                               SigtranTransport.Connection conn,
                                               AtomicBoolean stop,
                                               int targetRepeat,
                                               AtomicInteger started,
                                               AtomicInteger completed,
                                               AtomicInteger failed,
                                               AtomicLong totalLatencyNs,
                                               AtomicInteger seqGen,
                                               List<String> errors,
                                               SigtranTransport.Server server,
                                               ExecutorService exec) {
        Map<String, DialogueSession> activeByTxId = new ConcurrentHashMap<>();
        Set<DialogueSession> inFlight = ConcurrentHashMap.newKeySet();
        BlockingQueue<DecodedFrame> fallbackInbox = new LinkedBlockingQueue<>();
        Set<Future<?>> dialogueFutures = ConcurrentHashMap.newKeySet();

        try (conn) {
            Map<String, String> connVars = new HashMap<>();
            if (!scenario.init().isEmpty()) {
                if (!executeSerialSteps(scenario, conn, scenario.init(), connVars, scenario.timeoutMs(), true)) {
                    return;
                }
            } else if (scenario.m3ua().autoHandshake()) {
                if (!performServerHandshake(scenario, conn)) {
                    return;
                }
            }

            if (scenario.traffic().isEmpty()) {
                int done = completed.incrementAndGet();
                if (targetRepeat > 0 && done + failed.get() >= targetRepeat) {
                    stop.set(true);
                    try { server.close(); } catch (Exception ignored) {}
                }
                return;
            }

            // Server-initiated traffic (first step is SEND or DELAY)
            if (scenario.traffic().get(0).action() != Step.Action.RECEIVE) {
                runInitiatedDialogues(scenario, conn, connVars,
                        targetRepeat > 0 ? targetRepeat : 1,
                        completed, failed, totalLatencyNs, seqGen, errors, exec, stop, server);
                return;
            }

            // Reactive server: single reader loop multiplexes concurrent TCAP dialogues by DTID
            boolean expectsBeat = expectsM3uaType(scenario.traffic(), M3uaType.BEAT);
            boolean expectsNtfy = expectsM3uaType(scenario.traffic(), M3uaType.NTFY);
            long pollMs = Math.min(200L, scenario.timeoutMs());
            long idleSinceNs = System.nanoTime();

            while (!stop.get() || !inFlight.isEmpty()) {
                if (targetRepeat > 0 && completed.get() + failed.get() >= targetRepeat && inFlight.isEmpty()) {
                    break;
                }
                M3uaMessage raw;
                try {
                    raw = conn.receive(pollMs);
                } catch (SocketTimeoutException te) {
                    if (stop.get() && inFlight.isEmpty()) break;
                    if (targetRepeat <= 0) continue; // long-lived idle server
                    long idleMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - idleSinceNs);
                    if (inFlight.isEmpty() && started.get() < targetRepeat && idleMs >= scenario.timeoutMs()) {
                        failed.incrementAndGet();
                        errors.add("Server timed out after " + scenario.timeoutMs() + " ms waiting for dialogue");
                        LOG.warn("[{}] Timed out waiting for dialogue", scenario.name());
                        break;
                    }
                    continue;
                }

                if (raw == null) {
                    LOG.info("Peer {} closed connection cleanly", conn.remoteAddress());
                    break;
                }
                idleSinceNs = System.nanoTime();

                if (handleAutoControl(scenario, conn, raw, expectsBeat, expectsNtfy)) {
                    if (FrameCodec.classifyM3ua(raw) == M3uaType.ASPDN) {
                        LOG.info("Peer {} sent ASPDN -> ASPDN_ACK, closing association", conn.remoteAddress());
                        break;
                    }
                    continue;
                }

                DecodedFrame frame = FrameCodec.decode(raw);
                String dtid = frame.dtidKey();
                DialogueSession existing = dtid != null ? activeByTxId.get(dtid) : null;
                if (existing != null) {
                    existing.inbox.offer(frame);
                    continue;
                }

                // Uncorrelated frame: check if we should start a new dialogue
                if (targetRepeat > 0) {
                    int claimed = started.incrementAndGet();
                    if (claimed > targetRepeat) {
                        started.decrementAndGet();
                        if (!inFlight.isEmpty()) {
                            fallbackInbox.offer(frame);
                            continue;
                        }
                        break;
                    }
                }

                int seq = seqGen.getAndIncrement();
                DialogueSession session = new DialogueSession(seq, connVars);
                session.inbox.offer(frame);
                inFlight.add(session);

                Future<?>[] fHolder = new Future<?>[1];
                Future<?> f = exec.submit(() -> {
                    long iterStart = System.nanoTime();
                    try {
                        runDialogueSteps(scenario, conn, session, activeByTxId, fallbackInbox);
                        totalLatencyNs.addAndGet(System.nanoTime() - iterStart);
                        int done = completed.incrementAndGet();
                        LOG.info("[{}] Completed dialogue #{}", scenario.name(), done);
                    } catch (Exception e) {
                        if (!stop.get()) {
                            failed.incrementAndGet();
                            errors.add("Dialogue #" + seq + " failed: " + e.getMessage());
                            LOG.error("[{}] Dialogue #{} failed: {}", scenario.name(), seq, e.getMessage());
                        }
                    } finally {
                        unregisterDialogue(session, activeByTxId, inFlight);
                        if (fHolder[0] != null) dialogueFutures.remove(fHolder[0]);
                        if (targetRepeat > 0 && completed.get() + failed.get() >= targetRepeat) {
                            stop.set(true);
                            try { server.close(); } catch (Exception ignored) {}
                        }
                    }
                });
                fHolder[0] = f;
                dialogueFutures.add(f);
            }
        } catch (Exception e) {
            if (!stop.get()) {
                failed.incrementAndGet();
                errors.add("Connection failed: " + e.getMessage());
                LOG.error("[{}] Connection error: {}", scenario.name(), e.getMessage());
            }
        } finally {
            signalEof(inFlight, fallbackInbox);
            for (Future<?> f : List.copyOf(dialogueFutures)) {
                try { f.get(2, TimeUnit.SECONDS); } catch (Exception ignored) { f.cancel(true); }
            }
        }
    }

    private static RunResult runClient(SigtranScenario scenario) throws IOException {
        long startNs = System.nanoTime();
        AtomicInteger completed = new AtomicInteger();
        AtomicInteger failed = new AtomicInteger();
        AtomicLong totalLatencyNs = new AtomicLong();
        AtomicInteger seqGen = new AtomicInteger(1);
        List<String> errors = Collections.synchronizedList(new ArrayList<>());
        int iterations = Math.max(1, scenario.repeat());

        LOG.info("Connecting SIGTRAN client '{}' to {}:{} ({}, repeat={}, concurrency={})",
                scenario.name(), scenario.host(), scenario.port(), scenario.transport(), iterations, scenario.concurrency());

        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
             SigtranTransport.Connection conn = SigtranTransport.connect(
                     scenario.transport(), scenario.host(), scenario.port(), (int) scenario.timeoutMs())) {
            Map<String, String> connVars = new HashMap<>();
            if (!scenario.init().isEmpty()) {
                if (!executeSerialSteps(scenario, conn, scenario.init(), connVars, scenario.timeoutMs(), false)) {
                    throw new IOException("Peer closed connection during init");
                }
            } else if (scenario.m3ua().autoHandshake()) {
                performClientHandshake(scenario, conn);
            }

            if (scenario.traffic().isEmpty()) {
                completed.incrementAndGet();
            } else {
                runInitiatedDialogues(scenario, conn, connVars, iterations,
                        completed, failed, totalLatencyNs, seqGen, errors, exec, new AtomicBoolean(false), null);
            }
        } catch (Exception e) {
            failed.incrementAndGet();
            errors.add(e.getMessage());
            LOG.error("[{}] Client failed: {}", scenario.name(), e.getMessage());
        }

        long totalMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
        double avgMs = completed.get() > 0 ? (totalLatencyNs.get() / 1_000_000.0) / completed.get() : 0.0;
        return new RunResult(scenario.name(), scenario.role(), scenario.transport(),
                completed.get(), failed.get(), totalMs, avgMs, List.copyOf(errors));
    }

    private static void runInitiatedDialogues(SigtranScenario scenario,
                                              SigtranTransport.Connection conn,
                                              Map<String, String> connVars,
                                              int iterations,
                                              AtomicInteger completed,
                                              AtomicInteger failed,
                                              AtomicLong totalLatencyNs,
                                              AtomicInteger seqGen,
                                              List<String> errors,
                                              ExecutorService exec,
                                              AtomicBoolean stop,
                                              SigtranTransport.Server serverToClose) {
        Map<String, DialogueSession> activeByTxId = new ConcurrentHashMap<>();
        Set<DialogueSession> inFlight = ConcurrentHashMap.newKeySet();
        BlockingQueue<DecodedFrame> fallbackInbox = new LinkedBlockingQueue<>();
        AtomicBoolean readerStop = new AtomicBoolean(false);
        boolean expectsBeat = expectsM3uaType(scenario.traffic(), M3uaType.BEAT);
        boolean expectsNtfy = expectsM3uaType(scenario.traffic(), M3uaType.NTFY);

        // Background reader demultiplexes inbound frames by DTID across concurrent client dialogues
        Future<?> readerTask = exec.submit(() -> {
            try {
                while (!readerStop.get() && !stop.get()) {
                    M3uaMessage raw;
                    try {
                        raw = conn.receive(Math.min(500L, scenario.timeoutMs()));
                    } catch (SocketTimeoutException ignored) {
                        continue;
                    }
                    if (raw == null) break;
                    if (handleAutoControl(scenario, conn, raw, expectsBeat, expectsNtfy)) {
                        if (FrameCodec.classifyM3ua(raw) == M3uaType.ASPDN) break;
                        continue;
                    }
                    DecodedFrame frame = FrameCodec.decode(raw);
                    String dtid = frame.dtidKey();
                    DialogueSession target = dtid != null ? activeByTxId.get(dtid) : null;
                    if (target != null) {
                        target.inbox.offer(frame);
                    } else {
                        fallbackInbox.offer(frame);
                    }
                }
            } catch (Exception e) {
                if (!readerStop.get() && !stop.get()) {
                    LOG.debug("[{}] Reader terminated: {}", scenario.name(), e.getMessage());
                }
            } finally {
                signalEof(inFlight, fallbackInbox);
            }
        });

        Semaphore permits = new Semaphore(scenario.concurrency());
        List<Future<?>> tasks = new ArrayList<>(iterations);
        try {
            for (int i = 0; i < iterations && !stop.get(); i++) {
                try {
                    permits.acquire();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                int seq = seqGen.getAndIncrement();
                DialogueSession session = new DialogueSession(seq, connVars);
                inFlight.add(session);

                tasks.add(exec.submit(() -> {
                    long iterStart = System.nanoTime();
                    try {
                        runDialogueSteps(scenario, conn, session, activeByTxId, fallbackInbox);
                        totalLatencyNs.addAndGet(System.nanoTime() - iterStart);
                        int done = completed.incrementAndGet();
                        LOG.info("[{}] Completed dialogue #{}/{}", scenario.name(), done, iterations);
                    } catch (Exception e) {
                        failed.incrementAndGet();
                        errors.add("Dialogue #" + seq + ": " + e.getMessage());
                        LOG.error("[{}] Dialogue #{} failed: {}", scenario.name(), seq, e.getMessage());
                    } finally {
                        unregisterDialogue(session, activeByTxId, inFlight);
                        permits.release();
                    }
                }));
            }
            for (Future<?> t : tasks) {
                try { t.get(); } catch (Exception ignored) {}
            }
        } finally {
            readerStop.set(true);
            readerTask.cancel(true);
            if (serverToClose != null) {
                stop.set(true);
                try { serverToClose.close(); } catch (Exception ignored) {}
            }
        }
    }

    private static void runDialogueSteps(SigtranScenario scenario,
                                         SigtranTransport.Connection conn,
                                         DialogueSession session,
                                         Map<String, DialogueSession> activeByTxId,
                                         BlockingQueue<DecodedFrame> fallbackInbox) throws Exception {
        for (Step step : scenario.traffic()) {
            switch (step.action()) {
                case DELAY -> {
                    if (step.delayMs() > 0) {
                        Thread.sleep(step.delayMs());
                    }
                }
                case SEND -> {
                    OutboundFrame out = FrameCodec.buildOutbound(scenario.m3ua(), step.frame(), session.vars);
                    // Register OTID before sending so a fast reply cannot race ahead of map insertion
                    if (out.otidKey() != null) {
                        activeByTxId.put(out.otidKey(), session);
                        session.registeredTxIds.add(out.otidKey());
                    }
                    LOG.debug("[#{}] Sending M3UA {}", session.seq, step.frame().m3ua());
                    conn.send(out.message());
                }
                case RECEIVE -> {
                    DecodedFrame frame = pollFrame(session, fallbackInbox, scenario.timeoutMs());
                    if (frame == null) {
                        throw new SocketTimeoutException("Timed out after " + scenario.timeoutMs()
                                + " ms waiting for M3UA " + step.frame().m3ua());
                    }
                    if (frame == EOF_MARKER) {
                        throw new IOException("Peer closed connection while expecting M3UA " + step.frame().m3ua());
                    }
                    FrameCodec.verifyAndStore(step.frame(), frame, session.vars);
                }
            }
        }
    }

    private static DecodedFrame pollFrame(DialogueSession session,
                                          BlockingQueue<DecodedFrame> fallbackInbox,
                                          long timeoutMs) throws InterruptedException {
        DecodedFrame direct = session.inbox.poll();
        if (direct != null) return direct;
        // If this session has registered a TCAP OTID, replies arrive strictly in session.inbox via DTID routing
        if (!session.registeredTxIds.isEmpty()) {
            return session.inbox.poll(timeoutMs, TimeUnit.MILLISECONDS);
        }
        // Uncorrelated receive (e.g. non-DATA frame or TC_UNI): check both queues until deadline
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (true) {
            DecodedFrame f = session.inbox.poll();
            if (f != null) return f;
            f = fallbackInbox.poll();
            if (f != null) return f;
            long remMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
            if (remMs <= 0) return null;
            f = session.inbox.poll(Math.min(20L, remMs), TimeUnit.MILLISECONDS);
            if (f != null) return f;
        }
    }

    private static void unregisterDialogue(DialogueSession session,
                                           Map<String, DialogueSession> activeByTxId,
                                           Set<DialogueSession> inFlight) {
        inFlight.remove(session);
        for (String txId : session.registeredTxIds) {
            activeByTxId.remove(txId, session);
        }
    }

    private static void signalEof(Set<DialogueSession> inFlight, BlockingQueue<DecodedFrame> fallbackInbox) {
        fallbackInbox.offer(EOF_MARKER);
        for (DialogueSession s : inFlight) {
            s.inbox.offer(EOF_MARKER);
        }
    }

    private static void performClientHandshake(SigtranScenario scenario, SigtranTransport.Connection conn) throws IOException {
        LOG.info("Sending M3UA ASPUP");
        conn.send(M3uaMessage.aspUp());
        M3uaMessage upAck = receiveFiltered(scenario, conn, scenario.timeoutMs(), false, false);
        if (upAck == null || FrameCodec.classifyM3ua(upAck) != M3uaType.ASPUP_ACK) {
            throw new IOException("Expected ASPUP_ACK, got " + (upAck == null ? "EOF" : FrameCodec.decode(upAck).m3uaTypeLabel()));
        }
        LOG.info("Received ASPUP_ACK. Sending M3UA ASPAC");
        conn.send(M3uaMessage.aspActive(1));
        M3uaMessage acAck = receiveFiltered(scenario, conn, scenario.timeoutMs(), false, false);
        if (acAck == null || FrameCodec.classifyM3ua(acAck) != M3uaType.ASPAC_ACK) {
            throw new IOException("Expected ASPAC_ACK, got " + (acAck == null ? "EOF" : FrameCodec.decode(acAck).m3uaTypeLabel()));
        }
        LOG.info("M3UA association ACTIVE");
    }

    private static boolean performServerHandshake(SigtranScenario scenario, SigtranTransport.Connection conn) throws IOException {
        M3uaMessage first = receiveFiltered(scenario, conn, scenario.timeoutMs(), false, false);
        if (first == null) return false;
        if (FrameCodec.classifyM3ua(first) != M3uaType.ASPUP) {
            throw new IOException("Expected ASPUP during handshake, got " + FrameCodec.decode(first).m3uaTypeLabel());
        }
        conn.send(M3uaMessage.aspUpAck());
        LOG.info("Handshake: ASPUP -> ASPUP_ACK");

        M3uaMessage second = receiveFiltered(scenario, conn, scenario.timeoutMs(), false, false);
        if (second == null) return false;
        if (FrameCodec.classifyM3ua(second) != M3uaType.ASPAC) {
            throw new IOException("Expected ASPAC during handshake, got " + FrameCodec.decode(second).m3uaTypeLabel());
        }
        conn.send(M3uaMessage.aspActiveAck());
        LOG.info("Handshake: ASPAC -> ASPAC_ACK (Association ACTIVE)");
        return true;
    }

    private static boolean executeSerialSteps(SigtranScenario scenario,
                                              SigtranTransport.Connection conn,
                                              List<Step> steps,
                                              Map<String, String> vars,
                                              long timeoutMs,
                                              boolean allowCleanEofOnFirst) throws IOException {
        for (int i = 0; i < steps.size(); i++) {
            Step step = steps.get(i);
            switch (step.action()) {
                case DELAY -> {
                    if (step.delayMs() > 0) {
                        try { Thread.sleep(step.delayMs()); }
                        catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
                    }
                }
                case SEND -> {
                    OutboundFrame out = FrameCodec.buildOutbound(scenario.m3ua(), step.frame(), vars);
                    conn.send(out.message());
                }
                case RECEIVE -> {
                    boolean expectBeat = step.frame().m3ua() == M3uaType.BEAT;
                    boolean expectNtfy = step.frame().m3ua() == M3uaType.NTFY;
                    M3uaMessage raw = receiveFiltered(scenario, conn, timeoutMs, expectBeat, expectNtfy);
                    if (raw == null) {
                        if (allowCleanEofOnFirst && i == 0) return false;
                        throw new IOException("Peer closed connection while expecting M3UA " + step.frame().m3ua());
                    }
                    FrameCodec.verifyAndStore(step.frame(), FrameCodec.decode(raw), vars);
                }
            }
        }
        return true;
    }

    private static M3uaMessage receiveFiltered(SigtranScenario scenario,
                                               SigtranTransport.Connection conn,
                                               long timeoutMs,
                                               boolean expectingBeat,
                                               boolean expectingNtfy) throws IOException {
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeoutMs));
        while (true) {
            long remMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime()));
            M3uaMessage msg = conn.receive(remMs);
            if (msg == null) return null;
            if (handleAutoControl(scenario, conn, msg, expectingBeat, expectingNtfy)) {
                if (FrameCodec.classifyM3ua(msg) == M3uaType.ASPDN) return null;
                continue;
            }
            return msg;
        }
    }

    private static boolean handleAutoControl(SigtranScenario scenario,
                                             SigtranTransport.Connection conn,
                                             M3uaMessage msg,
                                             boolean expectingBeat,
                                             boolean expectingNtfy) throws IOException {
        M3uaType type = FrameCodec.classifyM3ua(msg);
        if (type == M3uaType.BEAT && !expectingBeat && Boolean.TRUE.equals(scenario.m3ua().autoBeat())) {
            LOG.debug("Auto-replying M3UA BEAT -> BEAT_ACK");
            conn.send(M3uaMessage.beatAck(msg));
            return true;
        }
        if (type == M3uaType.NTFY && !expectingNtfy) {
            LOG.debug("Ignoring unsolicited M3UA NTFY");
            return true;
        }
        if (type == M3uaType.ASPDN) {
            conn.send(M3uaMessage.aspDownAck());
            return true;
        }
        if (type == M3uaType.ASPIA) {
            conn.send(M3uaMessage.aspInactiveAck());
            return true;
        }
        return false;
    }

    private static boolean expectsM3uaType(List<Step> steps, M3uaType type) {
        for (Step s : steps) {
            if (s.action() == Step.Action.RECEIVE && s.frame().m3ua() == type) {
                return true;
            }
        }
        return false;
    }
}
