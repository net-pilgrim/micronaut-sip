package net.pilgrim.sip.rtp.media;

import net.pilgrim.sip.rtp.RtpPacket;
import net.pilgrim.sip.rtp.codec.G711AlawCodec;
import net.pilgrim.sip.rtp.codec.RtpCodec;
import net.pilgrim.sip.rtp.config.RtpConfiguration;
import net.pilgrim.sip.rtp.transport.RtpInboundPacket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RtpMediaManagerTest {

    private RtpMediaManager mediaManager;

    @BeforeEach
    void setUp() {
        RtpConfiguration config = new RtpConfiguration();
        config.setPortRangeStart(25000);
        config.setPortRangeEnd(26000);
        config.setBindAddress("127.0.0.1");
        config.setWorkerThreads(4);
        mediaManager = new RtpMediaManager(config);
    }

    @AfterEach
    void tearDown() {
        if (mediaManager != null) {
            mediaManager.close();
        }
    }

    @Test
    void createsAndBindsRtpMediaSession() throws Exception {
        String callId = "call-1001";
        RtpMediaSession session = mediaManager.createSession(callId);

        assertNotNull(session);
        assertEquals(callId, session.getCallId());
        assertTrue(session.getLocalPort() >= 25000 && session.getLocalPort() <= 26000);
        assertTrue(session.getLocalPort() % 2 == 0);
        assertEquals(1, mediaManager.getActiveSessionCount());

        mediaManager.terminateSession(callId);
        assertEquals(0, mediaManager.getActiveSessionCount());
    }

    @Test
    void exchangesAudioBetweenTwoSessions() throws Exception {
        RtpMediaSession aliceSession = mediaManager.createSession("call-alice");
        RtpMediaSession bobSession = mediaManager.createSession("call-bob");

        aliceSession.setRemoteAddress(new InetSocketAddress("127.0.0.1", bobSession.getLocalPort()));
        bobSession.setRemoteAddress(new InetSocketAddress("127.0.0.1", aliceSession.getLocalPort()));

        byte[] pcm16Le = new byte[320]; // 20ms silence frame
        for (int i = 0; i < pcm16Le.length; i++) {
            pcm16Le[i] = (byte) (i % 64);
        }

        StepVerifier.create(bobSession.incomingRtpPackets().take(1))
                .then(() -> aliceSession.sendAudioFrame(pcm16Le, true).block(Duration.ofSeconds(2)))
                .assertNext((RtpPacket packet) -> {
                    assertEquals(0, packet.getPayloadType());
                    assertEquals(160, packet.getPayload().length);
                    assertTrue(packet.isMarker());
                })
                .verifyComplete();

        assertEquals(1, aliceSession.getPacketsSent());
        assertEquals(1, bobSession.getPacketsReceived());
    }

    @Test
    void supportsOneHundredConcurrentSessions() throws Exception {
        int count = 100;
        List<RtpMediaSession> sessions = new ArrayList<>(count);
        Set<Integer> boundPorts = new HashSet<>();

        for (int i = 0; i < count; i++) {
            String callId = "call-" + i;
            RtpMediaSession session = mediaManager.createSession(callId);
            sessions.add(session);
            assertTrue(boundPorts.add(session.getLocalPort()), "Duplicate port: " + session.getLocalPort());
        }

        assertEquals(count, mediaManager.getActiveSessionCount());

        // Terminate half
        for (int i = 0; i < 50; i++) {
            mediaManager.terminateSession("call-" + i);
        }
        assertEquals(50, mediaManager.getActiveSessionCount());

        // Terminate remaining
        for (int i = 50; i < count; i++) {
            mediaManager.terminateSession("call-" + i);
        }
        assertEquals(0, mediaManager.getActiveSessionCount());
    }

    @Test
    void closingSessionDirectlyAllowsRecreatingSameCallId() throws Exception {
        String callId = "call-recreate-1";
        RtpMediaSession first = mediaManager.createSession(callId);
        first.close();

        assertEquals(0, mediaManager.getActiveSessionCount());
        assertTrue(mediaManager.findSession(callId).isEmpty());

        RtpMediaSession second = mediaManager.createSession(callId);
        assertNotSame(first, second);
        assertFalse(second.isClosed());
        assertEquals(1, mediaManager.getActiveSessionCount());
    }

    @Test
    void failedSessionConstructionReleasesPortsWithoutLeakingChannel() {
        RtpCodec failingCodec = new RtpCodec() {
            @Override public String name() { return "FAIL"; }
            @Override public int payloadType() { return 0; }
            @Override public int clockRate() { return 8000; }
            @Override public byte[] encodePcm16Le(byte[] pcm16Le) { return pcm16Le; }
            @Override public byte[] decodeToPcm16Le(byte[] payload) { return payload; }
            @Override
            public RtpCodec newInstance() {
                throw new IllegalStateException("codec init failure");
            }
        };

        int availableBefore = mediaManager.getPortManager().getAvailablePortCount();
        assertThrows(IOException.class, () -> mediaManager.createSession("call-fail", null, failingCodec));
        assertEquals(availableBefore, mediaManager.getPortManager().getAvailablePortCount());
        assertEquals(0, mediaManager.getActiveSessionCount());
    }

    @Test
    void setCodecUpdatesPacketizerPayloadType() throws Exception {
        RtpMediaSession sender = mediaManager.createSession("call-codec-tx");
        RtpMediaSession receiver = mediaManager.createSession("call-codec-rx");

        sender.setRemoteAddress(new InetSocketAddress("127.0.0.1", receiver.getLocalPort()));
        sender.setCodec(new G711AlawCodec());

        byte[] pcm16Le = new byte[320];
        StepVerifier.create(receiver.incomingRtpPackets().take(1))
                .then(() -> sender.sendAudioFrame(pcm16Le, true).block(Duration.ofSeconds(2)))
                .assertNext(packet -> assertEquals(8, packet.getPayloadType()))
                .verifyComplete();
    }

    @Test
    void disablesSymmetricRtpLatchingWhenConfiguredFalse() throws Exception {
        RtpConfiguration cfg = new RtpConfiguration();
        cfg.setPortRangeStart(26100);
        cfg.setPortRangeEnd(26200);
        cfg.setBindAddress("127.0.0.1");
        cfg.setSymmetricRtp(false);

        try (RtpMediaManager noLatchManager = new RtpMediaManager(cfg)) {
            InetSocketAddress initialRemote = new InetSocketAddress("127.0.0.1", 40000);
            RtpMediaSession session = noLatchManager.createSession("call-no-latch", initialRemote, null);
            InetSocketAddress otherSender = new InetSocketAddress("127.0.0.1", 45555);
            session.onInboundPacket(new RtpInboundPacket(new RtpPacket(false, 0, 1, 160, 1234L, new byte[160]), otherSender));
            assertEquals(initialRemote, session.getRemoteAddress());
        }
    }
}
