package net.pilgrim.sgw.m3ua;

import com.sun.nio.sctp.MessageInfo;
import com.sun.nio.sctp.SctpChannel;
import net.pilgrim.sgw.asn1.inap.InapCamelCodec;
import net.pilgrim.sgw.asn1.tcap.TcapBerCodec;
import net.pilgrim.sgw.m3ua.sccp.SccpCodec;
import net.pilgrim.sgw.m3ua.sccp.SccpMessage;
import net.pilgrim.sgw.model.TcapComponent;
import net.pilgrim.sgw.model.TcapMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Closeable;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * M3UA (RFC 4666) Client supporting SCTP and TCP connections.
 * Communicates with an SS7/SIGTRAN SCP (e.g. Seagull) by encapsulating TCAP dialogues into SCCP UDT and M3UA DATA.
 */
public class M3uaClient implements Closeable {

    private static final Logger LOG = LoggerFactory.getLogger(M3uaClient.class);
    public static final int DEFAULT_MAX_MESSAGE_SIZE = 65_536;
    public static final long DEFAULT_TRANSACTION_TIMEOUT_MS = 5_000L;

    public enum Transport {
        SCTP,
        TCP
    }

    public enum State {
        DOWN,
        INACTIVE,
        ACTIVE,
        CLOSED
    }

    private final String host;
    private final int port;
    private final Transport transport;
    private final int opc;
    private final int dpc;
    private final int callingSsn;
    private final int calledSsn;

    private volatile State state = State.DOWN;
    private volatile int maxMessageSize = DEFAULT_MAX_MESSAGE_SIZE;
    private volatile long transactionTimeoutMs = DEFAULT_TRANSACTION_TIMEOUT_MS;
    private Socket tcpSocket;
    private SctpChannel sctpChannel;
    private OutputStream outputStream;
    private InputStream inputStream;
    private Thread workerThread;
    private final AtomicBoolean running = new AtomicBoolean(false);

    private final CompletableFuture<Void> aspUpFuture = new CompletableFuture<>();
    private final CompletableFuture<Void> aspActiveFuture = new CompletableFuture<>();

    private final Map<String, CompletableFuture<TcapMessage>> pendingTransactions = new ConcurrentHashMap<>();
    private final AtomicInteger txCounter = new AtomicInteger(1);

    public M3uaClient(String host, int port) {
        this(host, port, Transport.TCP, 1, 2, SccpMessage.SSN_CAP_SSF, SccpMessage.SSN_CAP_SCF);
    }

    public M3uaClient(String host, int port, Transport transport, int opc, int dpc, int callingSsn, int calledSsn) {
        this.host = host;
        this.port = port;
        this.transport = transport;
        this.opc = opc;
        this.dpc = dpc;
        this.callingSsn = callingSsn;
        this.calledSsn = calledSsn;
    }

    /**
     * Connects to the remote M3UA peer and completes ASPUP / ASPAC handshake.
     */
    public synchronized CompletableFuture<Void> start() {
        if (state == State.ACTIVE || state == State.INACTIVE) {
            return CompletableFuture.completedFuture(null);
        }

        CompletableFuture<Void> readyFuture = new CompletableFuture<>();

        try {
            if (transport == Transport.SCTP) {
                tryConnectSctp();
            } else {
                connectTcp();
            }

            running.set(true);
            workerThread = new Thread(this::receiveLoop, "m3ua-worker-" + port);
            workerThread.setDaemon(true);
            workerThread.start();

            // Initiate ASPUP
            LOG.info("Sending M3UA ASPUP to {}:{}", host, port);
            sendRaw(M3uaCodec.encode(M3uaMessage.aspUp()));

            // Chain handshake: ASPUP_ACK -> send ASPAC -> ASPAC_ACK -> ready
            aspUpFuture.thenCompose(v -> {
                LOG.info("Received ASPUP_ACK. Sending M3UA ASPAC (Active, Override) to {}:{}", host, port);
                state = State.INACTIVE;
                sendRaw(M3uaCodec.encode(M3uaMessage.aspActive(1)));
                return aspActiveFuture;
            }).thenRun(() -> {
                state = State.ACTIVE;
                LOG.info("M3UA Association ACTIVE with {}:{}", host, port);
                readyFuture.complete(null);
            }).exceptionally(ex -> {
                readyFuture.completeExceptionally(ex);
                return null;
            });

        } catch (Exception e) {
            readyFuture.completeExceptionally(e);
        }

        return readyFuture;
    }

    private void connectTcp() throws Exception {
        LOG.info("Connecting M3UA over TCP to {}:{}", host, port);
        tcpSocket = new Socket();
        tcpSocket.connect(new InetSocketAddress(host, port), 5000);
        tcpSocket.setTcpNoDelay(true);
        outputStream = tcpSocket.getOutputStream();
        inputStream = tcpSocket.getInputStream();
    }

    private void tryConnectSctp() throws Exception {
        try {
            sctpChannel = SctpChannel.open();
            sctpChannel.connect(new InetSocketAddress(host, port));
            LOG.info("Connected M3UA over native SCTP to {}:{}", host, port);
        } catch (UnsupportedOperationException | UnsatisfiedLinkError e) {
            closeSctpQuietly();
            LOG.warn("Native SCTP not available ({}), falling back to TCP transport", e.getMessage());
            connectTcp();
        } catch (Exception e) {
            closeSctpQuietly();
            throw e;
        }
    }

    private void closeSctpQuietly() {
        if (sctpChannel != null) {
            try {
                sctpChannel.close();
            } catch (Exception ignored) {}
            sctpChannel = null;
        }
    }

    private synchronized void sendRaw(byte[] bytes) {
        try {
            if (sctpChannel != null) {
                MessageInfo msgInfo = MessageInfo.createOutgoing(null, 0);
                // Set PPI = 3 (M3UA)
                msgInfo.payloadProtocolID(3);
                sctpChannel.send(ByteBuffer.wrap(bytes), msgInfo);
            } else if (outputStream != null) {
                outputStream.write(bytes);
                outputStream.flush();
            }
        } catch (Exception e) {
            LOG.error("Failed to send M3UA message: {}", e.getMessage(), e);
        }
    }

    private void receiveLoop() {
        byte[] headerBuf = new byte[M3uaCodec.HEADER_LENGTH];
        try {
            while (running.get()) {
                if (inputStream != null) {
                    readFully(inputStream, headerBuf);
                    int length = ((headerBuf[4] & 0xFF) << 24) |
                            ((headerBuf[5] & 0xFF) << 16) |
                            ((headerBuf[6] & 0xFF) << 8) |
                            (headerBuf[7] & 0xFF);

                    if (length < M3uaCodec.HEADER_LENGTH || length > maxMessageSize) {
                        LOG.warn("Rejecting M3UA frame with invalid length {} (allowed {}..{})",
                                length, M3uaCodec.HEADER_LENGTH, maxMessageSize);
                        break;
                    }

                    byte[] fullMsg = new byte[length];
                    System.arraycopy(headerBuf, 0, fullMsg, 0, M3uaCodec.HEADER_LENGTH);
                    readFully(inputStream, fullMsg, M3uaCodec.HEADER_LENGTH, length - M3uaCodec.HEADER_LENGTH);

                    handleIncoming(M3uaCodec.decode(fullMsg));
                } else if (sctpChannel != null) {
                    ByteBuffer buf = ByteBuffer.allocate(maxMessageSize);
                    MessageInfo msgInfo = sctpChannel.receive(buf, null, null);
                    if (msgInfo == null || msgInfo.bytes() < 0) break;
                    buf.flip();
                    if (buf.remaining() == 0) continue;
                    if (buf.remaining() < M3uaCodec.HEADER_LENGTH) {
                        LOG.warn("Ignoring short SCTP message ({} bytes)", buf.remaining());
                        continue;
                    }
                    byte[] data = new byte[buf.remaining()];
                    buf.get(data);
                    handleIncoming(M3uaCodec.decode(data));
                }
            }
        } catch (Exception e) {
            if (running.get()) {
                LOG.error("M3UA receive loop terminated: {}", e.getMessage());
            }
        } finally {
            close();
        }
    }

    private void readFully(InputStream in, byte[] buf) throws Exception {
        readFully(in, buf, 0, buf.length);
    }

    private void readFully(InputStream in, byte[] buf, int offset, int len) throws Exception {
        int read = 0;
        while (read < len) {
            int r = in.read(buf, offset + read, len - read);
            if (r < 0) throw new java.io.EOFException("Premature EOF reading M3UA frame");
            read += r;
        }
    }

    private void handleIncoming(M3uaMessage msg) {
        LOG.debug("Received M3UA message: class={}, type={}", msg.getMessageClass(), msg.getMessageType());

        // ASPSM
        if (msg.getMessageClass() == M3uaMessage.CLASS_ASPSM) {
            if (msg.getMessageType() == M3uaMessage.TYPE_ASPUP_ACK) {
                aspUpFuture.complete(null);
            } else if (msg.getMessageType() == M3uaMessage.TYPE_BEAT) {
                sendRaw(M3uaCodec.encode(M3uaMessage.beatAck()));
            }
        }
        // ASPTM
        else if (msg.getMessageClass() == M3uaMessage.CLASS_ASPTM) {
            if (msg.getMessageType() == M3uaMessage.TYPE_ASPAC_ACK) {
                aspActiveFuture.complete(null);
            }
        }
        // TRANSFER (DATA)
        else if (msg.getMessageClass() == M3uaMessage.CLASS_TRANSFER && msg.getMessageType() == M3uaMessage.TYPE_DATA) {
            msg.findParameter(M3uaParameter.TAG_PROTOCOL_DATA).ifPresent(param -> {
                byte[] protoData = param.getValue();
                if (protoData.length > 12) {
                    byte[] sccpBytes = new byte[protoData.length - 12];
                    System.arraycopy(protoData, 12, sccpBytes, 0, sccpBytes.length);
                    try {
                        SccpMessage sccp = SccpCodec.decode(sccpBytes);
                        TcapMessage tcap = TcapBerCodec.decode(sccp.getUserData());
                        dispatchTcapResponse(tcap);
                    } catch (Exception e) {
                        LOG.warn("Failed decoding SCCP/TCAP payload from M3UA DATA: {}", e.getMessage());
                    }
                }
            });
        }
    }

    private void dispatchTcapResponse(TcapMessage tcap) {
        String dtid = tcap.getDtid();
        if (dtid == null || dtid.isBlank()) {
            LOG.warn("Dropping inbound TCAP response with missing DTID (type={})", tcap.getType());
            return;
        }
        String key = dtid.toLowerCase(Locale.ROOT);
        CompletableFuture<TcapMessage> future = pendingTransactions.remove(key);
        if (future != null) {
            future.complete(tcap);
        } else {
            // Never fall back to completing an unrelated pending transaction (prevents cross-call hijacking)
            LOG.warn("Dropping unsolicited/unmatched TCAP response for DTID {} (pending={})", key, pendingTransactions.size());
        }
    }

    /**
     * Sends a CAMEL InitialDP query to the SCP over M3UA/SCCP/TCAP.
     */
    public CompletableFuture<TcapMessage> sendInitialDp(int serviceKey, String calledParty, String callingParty) {
        String otid = String.format("%08x", txCounter.getAndIncrement());

        TcapComponent idpComp = TcapComponent.invoke(1, "initialDP", Map.of(
                "serviceKey", serviceKey,
                "calledPartyNumber", calledParty,
                "callingPartyNumber", callingParty
        ));

        TcapMessage begin = TcapMessage.begin(otid, "cap-gsmSSF-to-gsmSCF-AC", List.of(idpComp));
        return sendTcap(begin);
    }

    /**
     * Sends a TcapMessage over M3UA with strict DTID correlation and bounded transaction timeout.
     */
    public CompletableFuture<TcapMessage> sendTcap(TcapMessage message) {
        if (state == State.CLOSED) {
            return CompletableFuture.failedFuture(new java.io.IOException("M3UA client is closed"));
        }
        CompletableFuture<TcapMessage> responseFuture = new CompletableFuture<>();
        String txId = message.getOtid() != null ? message.getOtid() : message.getDtid();
        String txKey = txId != null ? txId.toLowerCase(Locale.ROOT) : null;
        if (txKey != null) {
            pendingTransactions.put(txKey, responseFuture);
            responseFuture.orTimeout(transactionTimeoutMs, TimeUnit.MILLISECONDS)
                    .whenComplete((res, ex) -> pendingTransactions.remove(txKey, responseFuture));
        }

        byte[] tcapBytes = TcapBerCodec.encode(message);
        SccpMessage sccp = SccpMessage.udt(callingSsn, calledSsn, tcapBytes);
        byte[] sccpBytes = SccpCodec.encode(sccp);
        M3uaMessage m3uaData = M3uaMessage.data(opc, dpc, 3, 2, 0, 0, sccpBytes);

        sendRaw(M3uaCodec.encode(m3uaData));
        return responseFuture;
    }

    public long getTransactionTimeoutMs() {
        return transactionTimeoutMs;
    }

    public void setTransactionTimeoutMs(long transactionTimeoutMs) {
        if (transactionTimeoutMs <= 0) {
            throw new IllegalArgumentException("transactionTimeoutMs must be > 0");
        }
        this.transactionTimeoutMs = transactionTimeoutMs;
    }

    public int getPendingTransactionCount() {
        return pendingTransactions.size();
    }

    public State getState() {
        return state;
    }

    public Transport getActiveTransport() {
        return sctpChannel != null ? Transport.SCTP : Transport.TCP;
    }

    public int getMaxMessageSize() {
        return maxMessageSize;
    }

    public void setMaxMessageSize(int maxMessageSize) {
        if (maxMessageSize < M3uaCodec.HEADER_LENGTH) {
            throw new IllegalArgumentException("maxMessageSize must be >= " + M3uaCodec.HEADER_LENGTH);
        }
        this.maxMessageSize = maxMessageSize;
    }

    @Override
    public void close() {
        running.set(false);
        state = State.CLOSED;
        java.io.IOException closedEx = new java.io.IOException("M3UA client closed");
        aspUpFuture.completeExceptionally(closedEx);
        aspActiveFuture.completeExceptionally(closedEx);
        for (Map.Entry<String, CompletableFuture<TcapMessage>> entry : List.copyOf(pendingTransactions.entrySet())) {
            if (pendingTransactions.remove(entry.getKey(), entry.getValue())) {
                entry.getValue().completeExceptionally(closedEx);
            }
        }
        try {
            if (tcpSocket != null) tcpSocket.close();
            if (sctpChannel != null) {
                sctpChannel.close();
            }
        } catch (Exception ignored) {}
    }
}
