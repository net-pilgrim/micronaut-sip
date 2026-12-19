package net.pilgrim.sip;

import net.pilgrim.sip.annotation.SipBody;
import net.pilgrim.sip.client.ReactiveSipClient;
import net.pilgrim.sip.config.SipServerConfiguration;
import net.pilgrim.sip.model.*;
import net.pilgrim.sip.parser.SipParseException;
import net.pilgrim.sip.parser.SipParser;
import net.pilgrim.sip.router.SipDispatcher;
import net.pilgrim.sip.router.SipPatternMatcher;
import net.pilgrim.sip.router.SipRoute;
import net.pilgrim.sip.session.SipSession;
import net.pilgrim.sip.session.SipSessionManager;
import net.pilgrim.sip.session.state.ConfirmedDialogState;
import net.pilgrim.sip.session.state.TerminatedDialogState;
import net.pilgrim.sip.transport.SipNettyServer;
import net.pilgrim.sip.transport.SipResponseRouter;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for RFC 3261 framing, channel isolation, parser, URI, DTMF, routing, and dialog fixes (issue #22).
 */
class SipRfc3261HardeningTest {

    @Test
    void testSdpBodiesAreNeverMisclassifiedAsDtmf() {
        for (String sessionName : List.of("Audio", "Call", "0", "A", "123")) {
            SipRequest invite = SipRequest.builder(SipMethod.INVITE, "sip:bob@example.com")
                    .contentType("application/sdp")
                    .body("v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=" + sessionName + "\r\nt=0 0\r\n")
                    .build();
            assertFalse(invite.isDtmf(), "SDP with s=" + sessionName + " must NOT be classified as DTMF");
            assertTrue(invite.getDtmfSignal().isEmpty(), "SDP with s=" + sessionName + " must not parse as DTMF");
        }
    }

    @Test
    void testViaPreservesCommaSeparatedViasAndUsesProtocolDefaultPort() {
        SipRequest req = SipRequest.builder(SipMethod.INVITE, "sip:bob@example.com")
                .via("SIP/2.0/UDP 10.0.0.1:5060;branch=z9hG4bK-1;rport, SIP/2.0/UDP proxy.example.com:5060;branch=z9hG4bK-2")
                .build();
        req.processNatVia(new InetSocketAddress("203.0.113.9", 45000));

        String updated = req.getVia();
        assertTrue(updated.contains("received=203.0.113.9"));
        assertTrue(updated.contains("rport=45000"));
        assertTrue(updated.contains("proxy.example.com:5060;branch=z9hG4bK-2"),
                "Trailing comma-separated Via must be preserved: " + updated);
        assertEquals(2, ViaHeader.parseAll(updated).size());

        // Without rport and without sent-by port: MUST use protocol default (5060/5061), not ephemeral fallback port
        ViaHeader udpVia = ViaHeader.parse("SIP/2.0/UDP 198.51.100.2;branch=z9hG4bK-3");
        InetSocketAddress udpTarget = udpVia.resolveResponseAddress(new InetSocketAddress("198.51.100.2", 54321));
        assertEquals(5060, udpTarget.getPort());

        ViaHeader tlsVia = ViaHeader.parse("SIP/2.0/TLS 198.51.100.2;branch=z9hG4bK-4");
        InetSocketAddress tlsTarget = tlsVia.resolveResponseAddress(new InetSocketAddress("198.51.100.2", 54321));
        assertEquals(5061, tlsTarget.getPort());
    }

    @Test
    void testSipUriUserParamsTelSchemeAndValidation() {
        SipUri withUserParams = SipUri.parse("sip:+15551234567;phone-context=example.com@ims.example.com:5060;transport=tcp");
        assertEquals("+15551234567;phone-context=example.com", withUserParams.getUser());
        assertEquals("ims.example.com", withUserParams.getHost());
        assertEquals(5060, withUserParams.getPort());
        assertEquals("tcp", withUserParams.getParameter("transport"));

        SipUri extracted = SipUri.extractUri("sip:+1555;phone-context=ex@host.example.com;tag=xyz");
        assertEquals("+1555;phone-context=ex", extracted.getUser());
        assertEquals("host.example.com", extracted.getHost());

        SipUri tel = SipUri.parse("tel:+1-555-123-4567;phone-context=example.com");
        assertEquals("tel", tel.getScheme());
        assertEquals("+1-555-123-4567", tel.getUser());
        assertEquals("example.com", tel.getParameter("phone-context"));
        assertEquals("tel:+1-555-123-4567;phone-context=example.com", tel.toString());

        assertThrows(IllegalArgumentException.class, () -> SipUri.parse("sip:@"));
        assertThrows(IllegalArgumentException.class, () -> SipUri.parse("sip:alice@"));
        assertThrows(IllegalArgumentException.class, () -> SipUri.parse("sip:alice@host:0"));
        assertThrows(IllegalArgumentException.class, () -> SipUri.parse("sip:alice@host:70000"));
        assertThrows(IllegalArgumentException.class, () -> SipUri.parse("sip:alice@[2001:db8::1"));
    }

    @Test
    void testParserRejectsTruncatedBodyDuplicateClBadStatusAndDispatcherReturns505And501() {
        SipParser parser = new SipParser();

        String truncated = "MESSAGE sip:bob@example.com SIP/2.0\r\n" +
                "Via: SIP/2.0/UDP 127.0.0.1;branch=z9hG4bK-1\r\n" +
                "Content-Length: 10\r\n\r\nshort";
        assertThrows(SipParseException.class, () -> parser.parse(truncated));

        String dupCl = "MESSAGE sip:bob@example.com SIP/2.0\r\n" +
                "Via: SIP/2.0/UDP 127.0.0.1;branch=z9hG4bK-1\r\n" +
                "Content-Length: 0\r\nContent-Length: 0\r\n\r\n";
        assertThrows(SipParseException.class, () -> parser.parse(dupCl));

        String badStatusLow = "SIP/2.0 99 Invalid\r\nVia: SIP/2.0/UDP 127.0.0.1;branch=z9hG4bK-1\r\nContent-Length: 0\r\n\r\n";
        String badStatusHigh = "SIP/2.0 700 Invalid\r\nVia: SIP/2.0/UDP 127.0.0.1;branch=z9hG4bK-1\r\nContent-Length: 0\r\n\r\n";
        assertThrows(SipParseException.class, () -> parser.parse(badStatusLow));
        assertThrows(SipParseException.class, () -> parser.parse(badStatusHigh));

        SipDispatcher dispatcher = new SipDispatcher(null, new SipSessionManager());

        // SIP/7.0 -> 505 Version Not Supported
        String v7Raw = "OPTIONS sip:bob@example.com SIP/7.0\r\n" +
                "Via: SIP/2.0/UDP 127.0.0.1;branch=z9hG4bK-v7\r\n" +
                "To: <sip:bob@example.com>\r\nFrom: <sip:alice@example.com>;tag=1\r\n" +
                "Call-ID: v7-test\r\nCSeq: 1 OPTIONS\r\nContent-Length: 0\r\n\r\n";
        AtomicReference<SipResponse> v7Resp = new AtomicReference<>();
        dispatcher.dispatch((SipRequest) parser.parse(v7Raw), v7Resp::set);
        assertNotNull(v7Resp.get());
        assertEquals(SipStatus.VERSION_NOT_SUPPORTED, v7Resp.get().getStatusCode());
        assertEquals("SIP/2.0", v7Resp.get().getSipVersion());

        // Unknown extension method -> 501 Not Implemented
        String extRaw = "FOOBAR sip:bob@example.com SIP/2.0\r\n" +
                "Via: SIP/2.0/UDP 127.0.0.1;branch=z9hG4bK-ext\r\n" +
                "To: <sip:bob@example.com>\r\nFrom: <sip:alice@example.com>;tag=1\r\n" +
                "Call-ID: ext-test\r\nCSeq: 1 FOOBAR\r\nContent-Length: 0\r\n\r\n";
        AtomicReference<SipResponse> extResp = new AtomicReference<>();
        dispatcher.dispatch((SipRequest) parser.parse(extRaw), extResp::set);
        assertNotNull(extResp.get());
        assertEquals(SipStatus.NOT_IMPLEMENTED, extResp.get().getStatusCode());
    }

    @Test
    void testCaseInsensitiveBranchMatchingInResponseRouterAndDispatcher() {
        SipResponseRouter router = new SipResponseRouter();
        AtomicReference<SipResponse> received = new AtomicReference<>();
        router.registerListener("z9hG4bK-MiXeD:INVITE", received::set);

        SipResponse resp = new SipResponse(200, "OK");
        resp.getHeaders().addVia("SIP/2.0/UDP 127.0.0.1:5060;BRANCH=z9hg4bk-mixed");
        resp.getHeaders().setCSeq("1 INVITE");

        assertTrue(router.handleResponse(resp));
        assertSame(resp, received.get());

        SipDispatcher dispatcher = new SipDispatcher(null, new SipSessionManager());
        SipRequest reqUpper = SipRequest.builder(SipMethod.INVITE, "sip:bob@example.com")
                .via("SIP/2.0/UDP 127.0.0.1;branch=z9hG4bK-AbCd").build();
        SipRequest reqLower = SipRequest.builder(SipMethod.INVITE, "sip:bob@example.com")
                .via("SIP/2.0/UDP 127.0.0.1;branch=z9hg4bk-abcd").build();
        assertEquals(dispatcher.resolveTransactionKey(reqUpper), dispatcher.resolveTransactionKey(reqLower));
    }

    @Test
    void testLiteralRouteMatcherDoesNotMatchHostSubstringsAndRequiredSipBodyEnforced() throws Exception {
        SipPatternMatcher aiMatcher = new SipPatternMatcher("ai");
        assertTrue(aiMatcher.match(SipRequest.builder(SipMethod.INVITE, "sip:ai@example.com").build()).isPresent());
        assertFalse(aiMatcher.match(SipRequest.builder(SipMethod.INVITE, "sip:bob@mail.example.com").build()).isPresent(),
                "Literal route 'ai' must not match host substring 'mail'");
        assertFalse(aiMatcher.match(SipRequest.builder(SipMethod.INVITE, "sip:aiden@example.com").build()).isPresent(),
                "Literal route 'ai' must not match unrelated username 'aiden'");

        SipPatternMatcher confMatcher = new SipPatternMatcher("conf");
        assertTrue(confMatcher.match(SipRequest.builder(SipMethod.INVITE, "sip:conf=room1@example.com").build()).isPresent());

        SipPatternMatcher greetingMatcher = new SipPatternMatcher("greeting");
        assertTrue(greetingMatcher.match(SipRequest.builder(SipMethod.INVITE, "sip:alice+greeting@example.com").build()).isPresent());

        // @SipBody(required = true)
        class BodyController {
            @SuppressWarnings("unused")
            public void handle(@SipBody(required = true) String body) {}
        }
        BodyController ctrl = new BodyController();
        Method m = BodyController.class.getMethod("handle", String.class);
        SipRoute route = new SipRoute(SipMethod.MESSAGE, null, "", ctrl, m);
        SipSessionManager sm = new SipSessionManager();

        SipRequest emptyBodyReq = SipRequest.builder(SipMethod.MESSAGE, "sip:bob@example.com").build();
        assertThrows(IllegalArgumentException.class, () -> route.invoke(emptyBodyReq, sm));

        SipRequest withBodyReq = SipRequest.builder(SipMethod.MESSAGE, "sip:bob@example.com").body("hello").build();
        assertDoesNotThrow(() -> route.invoke(withBodyReq, sm));
    }

    @Test
    void testForkedDialogsDoNotCollideAndTerminatedStateCannotResurrect() throws Exception {
        SipSessionManager manager = new SipSessionManager();
        InetSocketAddress addr = new InetSocketAddress("127.0.0.1", 5060);

        SipSession fork1 = manager.getOrCreateDialog("call-fork", "local-1", "remote-a", addr);
        SipSession fork2 = manager.getOrCreateDialog("call-fork", "local-2", "remote-a", addr);
        assertNotSame(fork1, fork2, "Forked dialogs with distinct tags must not collide");
        assertEquals(2, manager.getActiveSessionCount());

        // Atomic TERMINATED transition under concurrent attempts to resurrect
        SipSession session = new SipSession("call-atomic");
        session.transitionTo(new TerminatedDialogState());
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(4);
        for (int i = 0; i < 4; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    for (int j = 0; j < 200; j++) {
                        session.transitionTo(new ConfirmedDialogState());
                        session.setState(SipSession.State.EARLY);
                    }
                } catch (InterruptedException ignored) {
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(5, TimeUnit.SECONDS));
        pool.shutdownNow();
        assertTrue(session.isTerminated(), "TERMINATED dialog must never transition back to active state");
    }

    @Test
    void testInDialogRequestsUseContactRemoteTargetReversedRecordRouteAndPerDialogCSeq() {
        SipServerConfiguration cfg = new SipServerConfiguration();
        cfg.setAdvertisedIp("198.51.100.42");
        cfg.setUdpPort(5060);

        SipResponseRouter router = new SipResponseRouter();
        SipDispatcher dispatcher = new SipDispatcher(null, new SipSessionManager(cfg), cfg);
        SipNettyServer server = new SipNettyServer(cfg, dispatcher, router);
        ReactiveSipClient client = new ReactiveSipClient(server, router, cfg);
        try {
            SipRequest invite1 = SipRequest.builder(SipMethod.INVITE, "sip:bob@example.com")
                    .callId("dlg-1").cseq(1, SipMethod.INVITE).build();
            SipResponse ok1 = invite1.createResponse(200);
            ok1.setContact("<sip:bob@203.0.113.10:5070;transport=udp>");
            ok1.getHeaders().add(SipHeaders.RECORD_ROUTE, "<sip:p1.example.com;lr>, <sip:p2.example.com;lr>");
            ok1.getHeaders().setRSeq(10L);

            SipRequest prack = client.buildPrack(invite1, ok1, SipTransport.UDP, null, null);
            assertEquals("sip:bob@203.0.113.10:5070;transport=udp", prack.getUri().toString());
            assertEquals(List.of("<sip:p2.example.com;lr>", "<sip:p1.example.com;lr>"),
                    prack.getHeaders().getAll(SipHeaders.ROUTE));
            assertEquals("2 PRACK", prack.getCSeq());

            // Second independent dialog must get its own CSeq sequence starting after its INVITE CSeq
            SipRequest invite2 = SipRequest.builder(SipMethod.INVITE, "sip:carol@example.com")
                    .callId("dlg-2").cseq(1, SipMethod.INVITE).build();
            SipResponse ok2 = invite2.createResponse(200);
            ok2.setContact("<sip:carol@203.0.113.20:5080>");
            ok2.getHeaders().setRSeq(1L);

            SipRequest prack2 = client.buildPrack(invite2, ok2, SipTransport.UDP, null, null);
            assertEquals("2 PRACK", prack2.getCSeq(), "Independent dialogs must not share a global CSeq counter");
        } finally {
            client.shutdown();
        }
    }

    @Test
    void testTcpStreamIdleTimeoutAndNoHostOnlyChannelHijacking() throws Exception {
        SipServerConfiguration cfg = new SipServerConfiguration();
        cfg.setUdpEnabled(false);
        cfg.setTcpEnabled(true);
        cfg.setTcpHost("127.0.0.1");
        cfg.setTcpPort(0);
        cfg.setStreamIdleTimeoutSeconds(1);

        SipResponseRouter router = new SipResponseRouter();
        SipDispatcher dispatcher = new SipDispatcher(null, new SipSessionManager(cfg), cfg);
        SipNettyServer server = new SipNettyServer(cfg, dispatcher, router);
        server.start();
        try {
            int tcpPort = server.getTcpPort();
            try (Socket clientA = new Socket("127.0.0.1", tcpPort)) {
                clientA.setSoTimeout(3000);
                // Sending server message to an unrelated port on 127.0.0.1 MUST NOT hijack clientA's socket
                SipResponse probe = new SipResponse(200, "OK");
                probe.getHeaders().setCallId("no-hijack");
                probe.getHeaders().setContentLength(0);
                server.sendTcp(probe, new InetSocketAddress("127.0.0.1", 1));

                // Idle Slowloris connection should be closed by IdleStateHandler after ~1s with 0 leaked bytes
                int b = clientA.getInputStream().read();
                assertEquals(-1, b, "Client A must receive EOF from idle timeout, not hijacked bytes from another destination");
            }
        } finally {
            server.stop();
        }
    }
}
