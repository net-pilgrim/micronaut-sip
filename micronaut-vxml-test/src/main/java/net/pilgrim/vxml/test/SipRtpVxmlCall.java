package net.pilgrim.vxml.test;

import net.pilgrim.sip.client.ReactiveSipClient;
import net.pilgrim.sip.dtmf.DtmfSignal;
import net.pilgrim.sip.model.SipMethod;
import net.pilgrim.sip.model.SipRequest;
import net.pilgrim.sip.model.SipResponse;
import net.pilgrim.sip.rtp.RtpPacket;
import net.pilgrim.sip.rtp.codec.G711AlawCodec;
import net.pilgrim.sip.rtp.codec.G711UlawCodec;
import net.pilgrim.sip.rtp.codec.RtpCodec;
import net.pilgrim.sip.rtp.media.Rfc4733DtmfHandler;
import net.pilgrim.vxml.speech.AsrClient;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Wire-level (Tier 2) Playwright-style VoiceXML driver that places a real SIP INVITE/ACK/BYE call,
 * exchanges G.711 RTP audio and SIP INFO / RFC 4733 DTMF over UDP, and decodes the received wire
 * audio back to 8 kHz PCM-16LE for health checks, WAV export, and perceptual {@link AsrClient} verification.
 */
public final class SipRtpVxmlCall implements AutoCloseable {

    private final ReactiveSipClient sipClient;
    private final InetSocketAddress sipServer;
    private final String callId;
    private final SipRequest inviteRequest;
    private final SipResponse inviteOkResponse;
    private final DatagramSocket rtpSocket;
    private final InetSocketAddress remoteRtpAddress;
    private final RtpCodec codec;

    private final ByteArrayOutputStream ivrPcm = new ByteArrayOutputStream();
    private final ByteArrayOutputStream callerPcm = new ByteArrayOutputStream();
    private final AtomicInteger packetsReceived = new AtomicInteger();
    private final AtomicInteger outboundSeq = new AtomicInteger(1);
    private final AtomicLong outboundTimestamp = new AtomicLong(160);
    private final long localSsrc = UUID.randomUUID().getMostSignificantBits() & 0xFFFF_FFFFL;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final AtomicBoolean hungUp = new AtomicBoolean(false);
    private final Thread receiverThread;

    private SipRtpVxmlCall(ReactiveSipClient sipClient,
                           InetSocketAddress sipServer,
                           String callId,
                           SipRequest inviteRequest,
                           SipResponse inviteOkResponse,
                           DatagramSocket rtpSocket,
                           InetSocketAddress remoteRtpAddress,
                           RtpCodec codec) {
        this.sipClient = sipClient;
        this.sipServer = sipServer;
        this.callId = callId;
        this.inviteRequest = inviteRequest;
        this.inviteOkResponse = inviteOkResponse;
        this.rtpSocket = rtpSocket;
        this.remoteRtpAddress = remoteRtpAddress;
        this.codec = codec;

        this.receiverThread = new Thread(this::receiveLoop, "vxml-rtp-rx-" + callId);
        this.receiverThread.setDaemon(true);
        this.receiverThread.start();
    }

    public static Builder dial(ReactiveSipClient sipClient, InetSocketAddress sipServer, String voicexmlUri) {
        return new Builder(sipClient, sipServer, voicexmlUri);
    }

    private void receiveLoop() {
        byte[] buf = new byte[2048];
        while (running.get() && !rtpSocket.isClosed()) {
            try {
                DatagramPacket dp = new DatagramPacket(buf, buf.length);
                rtpSocket.receive(dp);
                byte[] raw = Arrays.copyOfRange(dp.getData(), dp.getOffset(), dp.getOffset() + dp.getLength());
                if (raw.length < 12) {
                    continue;
                }
                RtpPacket pkt = RtpPacket.parse(raw);
                RtpCodec pktCodec = codecForPayloadType(pkt.getPayloadType());
                if (pktCodec != null && pkt.getPayload().length > 0) {
                    byte[] decoded = pktCodec.decodeToPcm16Le(pkt.getPayload());
                    synchronized (ivrPcm) {
                        ivrPcm.write(decoded, 0, decoded.length);
                    }
                    packetsReceived.incrementAndGet();
                }
            } catch (SocketTimeoutException ignored) {
                // Loop and re-check running flag
            } catch (Exception e) {
                if (running.get()) {
                    // Ignore transient malformed packet or socket shutdown race
                }
            }
        }
    }

    private static RtpCodec codecForPayloadType(int pt) {
        if (pt == 0) return new G711UlawCodec();
        if (pt == 8) return new G711AlawCodec();
        return null;
    }

    // --- Driving actions ---

    public SipRtpVxmlCall waitForAudio(Duration timeout) {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (packetsReceived.get() == 0 && System.currentTimeMillis() < deadline) {
            sleepQuietly(15);
        }
        if (packetsReceived.get() == 0) {
            throw new AssertionError("No RTP audio packets received within " + timeout + " (callId=" + callId + ")");
        }
        return this;
    }

    public SipRtpVxmlCall waitForAudioDuration(Duration minAudio, Duration timeout) {
        long minBytes = minAudio.toMillis() * VirtualVxmlMedia.BYTES_PER_MS;
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (capturedIvrByteCount() < minBytes && System.currentTimeMillis() < deadline) {
            sleepQuietly(20);
        }
        if (capturedIvrByteCount() < minBytes) {
            throw new AssertionError("Expected at least " + minAudio.toMillis() + " ms of RTP audio, got "
                    + (capturedIvrByteCount() / VirtualVxmlMedia.BYTES_PER_MS) + " ms (callId=" + callId + ")");
        }
        return this;
    }

    /**
     * Sends mid-dialog DTMF via RFC 6086 SIP INFO and asserts 200 OK.
     */
    public SipRtpVxmlCall pressDtmfInfo(char digit) {
        SipRequest info = SipRequest.builder(SipMethod.INFO, inviteRequest.getUri())
                .from(inviteRequest.getFrom())
                .to(inviteOkResponse.getTo())
                .callId(callId)
                .build();
        info.setDtmf(new DtmfSignal(digit, 160));
        SipResponse resp = sipClient.send(info, sipServer).block(Duration.ofSeconds(3));
        if (resp == null || resp.getStatusCode() != 200) {
            throw new AssertionError("Expected 200 OK for SIP INFO DTMF '" + digit + "', got "
                    + (resp != null ? resp.getStatusCode() : "null"));
        }
        return this;
    }

    /**
     * Sends an RFC 4733 {@code telephone-event} DTMF RTP packet train to the remote RTP endpoint.
     */
    public SipRtpVxmlCall pressDtmfRtp(char digit) throws IOException {
        if (remoteRtpAddress == null) {
            throw new IllegalStateException("Remote RTP address was not negotiated in SDP");
        }
        long ts = outboundTimestamp.addAndGet(160);
        List<RtpPacket> train = Rfc4733DtmfHandler.createPacketSequence(
                digit, 120, Rfc4733DtmfHandler.DEFAULT_PAYLOAD_TYPE, 8000,
                localSsrc, outboundSeq.get(), ts);
        outboundSeq.addAndGet(train.size());
        for (RtpPacket pkt : train) {
            byte[] encoded = pkt.toBytes();
            rtpSocket.send(new DatagramPacket(encoded, encoded.length, remoteRtpAddress));
        }
        return this;
    }

    /**
     * Encodes 8 kHz PCM-16LE audio using the negotiated codec and transmits 20 ms RTP frames to the server.
     */
    public SipRtpVxmlCall sendAudio(byte[] pcm16Le) throws IOException {
        if (remoteRtpAddress == null) {
            throw new IllegalStateException("Remote RTP address was not negotiated in SDP");
        }
        synchronized (callerPcm) {
            callerPcm.write(pcm16Le, 0, pcm16Le.length);
        }
        int frameBytes = VirtualVxmlMedia.FRAME_BYTES;
        for (int offset = 0; offset < pcm16Le.length; offset += frameBytes) {
            if (offset > 0) {
                java.util.concurrent.locks.LockSupport.parkNanos(java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(20));
            }
            int len = Math.min(frameBytes, pcm16Le.length - offset);
            byte[] slice = Arrays.copyOfRange(pcm16Le, offset, offset + len);
            byte[] payload = codec.encodePcm16Le(slice);
            int seq = outboundSeq.getAndIncrement() & 0xFFFF;
            long ts = outboundTimestamp.getAndAdd(len / 2);
            RtpPacket pkt = new RtpPacket(offset == 0, codec.payloadType(), seq, ts, localSsrc, payload);
            byte[] encoded = pkt.toBytes();
            rtpSocket.send(new DatagramPacket(encoded, encoded.length, remoteRtpAddress));
        }
        return this;
    }

    // --- Assertions & Artifacts ---

    public SipRtpVxmlCall expectNoClipping() {
        VirtualVxmlMedia.AudioStats stats = VirtualVxmlMedia.computeStats(getCapturedIvrPcm());
        if (stats.clippingSamples() > 0) {
            throw new AssertionError("Detected " + stats.clippingSamples() + " clipped samples on wire RTP audio");
        }
        return this;
    }

    public SipRtpVxmlCall expectHeard(String expectedSubstring, AsrClient verifier) {
        Objects.requireNonNull(verifier, "verifier AsrClient cannot be null");
        byte[] pcm = getCapturedIvrPcm();
        if (pcm.length == 0) {
            throw new AssertionError("No RTP audio captured to verify (callId=" + callId + ")");
        }
        String heard = verifier.recognize(pcm, null).block(Duration.ofSeconds(10));
        String normalized = heard != null ? heard : "";
        if (!normalized.toLowerCase(Locale.ROOT).contains(expectedSubstring.toLowerCase(Locale.ROOT))) {
            throw new AssertionError("Expected wire audio to contain '" + expectedSubstring
                    + "' but recognizer heard: '" + normalized + "'");
        }
        return this;
    }

    public SipRtpVxmlCall exportWav(Path wavPath) throws IOException {
        byte[] wav = VirtualVxmlMedia.encodeStereoWav(getCapturedIvrPcm(), getCapturedCallerPcm());
        if (wavPath.getParent() != null) {
            Files.createDirectories(wavPath.getParent());
        }
        Files.write(wavPath, wav);
        return this;
    }

    public byte[] getCapturedIvrPcm() {
        synchronized (ivrPcm) {
            return ivrPcm.toByteArray();
        }
    }

    public byte[] getCapturedCallerPcm() {
        synchronized (callerPcm) {
            return callerPcm.toByteArray();
        }
    }

    public int getPacketsReceived() {
        return packetsReceived.get();
    }

    public String getCallId() {
        return callId;
    }

    public SipResponse hangup() {
        if (hungUp.compareAndSet(false, true)) {
            running.set(false);
            try {
                return sipClient.sendBye(inviteRequest, inviteOkResponse, sipServer).block(Duration.ofSeconds(3));
            } finally {
                rtpSocket.close();
                try {
                    receiverThread.join(500);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        return null;
    }

    @Override
    public void close() {
        hangup();
    }

    private int capturedIvrByteCount() {
        synchronized (ivrPcm) {
            return ivrPcm.size();
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static InetSocketAddress parseRemoteRtp(String sdp, String fallbackHost) {
        if (sdp == null) return null;
        String ip = fallbackHost;
        int port = -1;
        for (String line : sdp.split("\\r?\\n")) {
            if (line.startsWith("c=IN IP4 ")) {
                ip = line.substring("c=IN IP4 ".length()).trim().split("/")[0];
            } else if (line.startsWith("m=audio ")) {
                String[] parts = line.split("\\s+");
                if (parts.length >= 2) {
                    port = Integer.parseInt(parts[1]);
                }
            }
        }
        return port > 0 ? new InetSocketAddress(ip, port) : null;
    }

    private static RtpCodec parseNegotiatedCodec(String sdp) {
        if (sdp != null) {
            for (String line : sdp.split("\\r?\\n")) {
                if (line.startsWith("m=audio ")) {
                    String[] parts = line.split("\\s+");
                    if (parts.length >= 4 && "8".equals(parts[3])) {
                        return new G711AlawCodec();
                    }
                }
            }
        }
        return new G711UlawCodec();
    }

    public static final class Builder {
        private final ReactiveSipClient sipClient;
        private final InetSocketAddress sipServer;
        private final String voicexmlUri;
        private String callId = "vxml-wire-" + UUID.randomUUID();
        private String userPart = "dialog";
        private String localHost = "127.0.0.1";

        Builder(ReactiveSipClient sipClient, InetSocketAddress sipServer, String voicexmlUri) {
            this.sipClient = Objects.requireNonNull(sipClient, "sipClient");
            this.sipServer = Objects.requireNonNull(sipServer, "sipServer");
            this.voicexmlUri = Objects.requireNonNull(voicexmlUri, "voicexmlUri");
        }

        public Builder withCallId(String callId) { this.callId = callId; return this; }
        public Builder withUserPart(String userPart) { this.userPart = userPart; return this; }
        public Builder withLocalHost(String localHost) {
            if (localHost != null && !localHost.isBlank()) this.localHost = localHost;
            return this;
        }

        public SipRtpVxmlCall connect() throws IOException {
            DatagramSocket socket = new DatagramSocket(0, InetAddress.getByName(localHost));
            socket.setSoTimeout(100);
            int localPort = socket.getLocalPort();

            String sdpOffer = """
                    v=0
                    o=VxmlPlaywright 1000 1000 IN IP4 %s
                    s=VxmlPlaywright
                    c=IN IP4 %s
                    t=0 0
                    m=audio %d RTP/AVP 0 8 101
                    a=rtpmap:0 PCMU/8000
                    a=rtpmap:8 PCMA/8000
                    a=rtpmap:101 telephone-event/8000
                    a=fmtp:101 0-15
                    a=sendrecv
                    """.formatted(localHost, localHost, localPort);

            String requestUri = "sip:" + userPart + "@" + sipServer.getHostString() + ":" + sipServer.getPort()
                    + ";voicexml=" + voicexmlUri;
            SipRequest invite = SipRequest.builder(SipMethod.INVITE, requestUri)
                    .from("<sip:playwright@" + localHost + ">;tag=pw-" + UUID.randomUUID().toString().substring(0, 8))
                    .to("<sip:" + userPart + "@" + sipServer.getHostString() + ">")
                    .callId(callId)
                    .contentType("application/sdp")
                    .body(sdpOffer)
                    .build();

            SipResponse ok = sipClient.send(invite, sipServer).block(Duration.ofSeconds(3));
            if (ok == null || ok.getStatusCode() != 200) {
                socket.close();
                throw new AssertionError("Expected 200 OK for SIP INVITE, got "
                        + (ok != null ? ok.getStatusCode() + " " + ok.getReasonPhrase() : "null"));
            }

            sipClient.sendAck(invite, ok, sipServer).block(Duration.ofSeconds(2));
            String sdpAnswer = ok.getBodyAsString();
            InetSocketAddress remoteRtp = parseRemoteRtp(sdpAnswer, sipServer.getHostString());
            RtpCodec negotiatedCodec = parseNegotiatedCodec(sdpAnswer);
            return new SipRtpVxmlCall(sipClient, sipServer, callId, invite, ok, socket, remoteRtp, negotiatedCodec);
        }
    }
}
