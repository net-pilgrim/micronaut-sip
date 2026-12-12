package net.pilgrim.sip.router;

import net.pilgrim.sip.config.SipServerConfiguration;
import net.pilgrim.sip.metrics.SipMetrics;
import net.pilgrim.sip.model.*;
import org.junit.jupiter.api.Test;
import reactor.test.scheduler.VirtualTimeScheduler;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SipTransactionManagerTest {

    @Test
    void testTransactionManagerCachingAndCounts() {
        SipTransactionManager tm = new SipTransactionManager(new SipServerConfiguration(), null, SipMetrics.NOOP);
        assertEquals(0, tm.getPendingTransactionCount());
        assertEquals(0, tm.getPending2xxRetransmissionCount());
        assertEquals(0, tm.getPendingReliableProvisionalCount());
        assertEquals(0, tm.getNonInviteResponseCacheSize());

        assertFalse(tm.hasPending2xxRetransmission("call-id-1"));
        assertFalse(tm.hasPendingReliableProvisional("call-id-1"));

        SipRequest req = new SipRequest(SipMethod.OPTIONS, new SipUri("user", "host"));
        req.getHeaders().setCallId("call-id-1");
        SipResponse resp = new SipResponse(200, "OK");

        tm.getNonInviteResponseCache().put("call-id-1", resp);
        assertEquals(1, tm.getNonInviteResponseCacheSize());

        tm.cancelAllPendingTimers();
        assertEquals(0, tm.getPendingTransactionCount());
    }

    @Test
    void testPrackKeyedByCallIdAndRSeqAndValidatesBeforeRemoval() {
        VirtualTimeScheduler scheduler = VirtualTimeScheduler.create();
        SipServerConfiguration cfg = new SipServerConfiguration();
        cfg.setTimerBDelayMs(32000);
        SipTransactionManager tm = new SipTransactionManager(cfg, null, SipMetrics.NOOP);
        tm.setTimerScheduler(scheduler);

        SipRequest invite = SipRequest.builder(SipMethod.INVITE, "sip:bob@biloxi.com")
                .from("<sip:alice@atlanta.com>;tag=a1")
                .to("<sip:bob@biloxi.com>")
                .callId("prack-rseq-call")
                .cseq(1, SipMethod.INVITE)
                .via("SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-prack-1")
                .build();
        invite.setTransport(SipTransport.TCP);

        SipResponse rel1 = SipResponse.sessionProgress(invite);
        rel1.getHeaders().set(SipHeaders.REQUIRE, "100rel");
        rel1.getHeaders().setRSeq(1);

        SipResponse rel2 = SipResponse.ringing(invite);
        rel2.getHeaders().set(SipHeaders.REQUIRE, "100rel");
        rel2.getHeaders().setRSeq(2);

        tm.trackReliableProvisionalIfApplicable(invite, rel1, r -> {});
        tm.trackReliableProvisionalIfApplicable(invite, rel2, r -> {});
        assertEquals(2, tm.getPendingReliableProvisionalCount());

        // Mismatched RAck must return false without deleting pending entries
        SipRequest badPrack = SipRequest.builder(SipMethod.PRACK, "sip:bob@biloxi.com")
                .callId("prack-rseq-call")
                .cseq(2, SipMethod.PRACK)
                .build();
        assertFalse(tm.acknowledgeReliableProvisional(badPrack, new SipRequestValidator.ParsedRack(99, 1, "INVITE")));
        assertEquals(2, tm.getPendingReliableProvisionalCount());

        // Valid RAck for RSeq=1 removes only RSeq=1
        assertTrue(tm.acknowledgeReliableProvisional(badPrack, new SipRequestValidator.ParsedRack(1, 1, "INVITE")));
        assertEquals(1, tm.getPendingReliableProvisionalCount());
        assertTrue(tm.hasPendingReliableProvisional("prack-rseq-call"));

        // Valid RAck for RSeq=2 clears remaining entry
        assertTrue(tm.acknowledgeReliableProvisional(badPrack, new SipRequestValidator.ParsedRack(2, 1, "INVITE")));
        assertEquals(0, tm.getPendingReliableProvisionalCount());
    }

    @Test
    void testReliableProvisionalTimeoutOnTcpCleansUpAndSends504() {
        VirtualTimeScheduler scheduler = VirtualTimeScheduler.create();
        SipServerConfiguration cfg = new SipServerConfiguration();
        cfg.setTimerBDelayMs(32000);
        SipTransactionManager tm = new SipTransactionManager(cfg, null, SipMetrics.NOOP);
        tm.setTimerScheduler(scheduler);

        SipRequest invite = SipRequest.builder(SipMethod.INVITE, "sip:bob@biloxi.com")
                .from("<sip:alice@atlanta.com>;tag=a1")
                .to("<sip:bob@biloxi.com>")
                .callId("prack-tcp-timeout")
                .cseq(1, SipMethod.INVITE)
                .via("SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-tcp-rel")
                .build();
        invite.setTransport(SipTransport.TCP);

        List<SipResponse> sent = new ArrayList<>();
        PendingServerTransaction tx = new PendingServerTransaction("z9hG4bK-tcp-rel", invite, sent::add);
        tm.getPendingTransactions().put(tx.getTransactionKey(), tx);

        SipResponse rel = SipResponse.ringing(invite);
        rel.getHeaders().set(SipHeaders.REQUIRE, "100rel");
        rel.getHeaders().setRSeq(1);
        tm.trackReliableProvisionalIfApplicable(invite, rel, sent::add);
        assertEquals(1, tm.getPendingReliableProvisionalCount());

        // Advance past 64*T1 -> TCP entry must NOT leak and must emit 504 Server Time-out on INVITE
        scheduler.advanceTimeBy(Duration.ofSeconds(33));
        assertEquals(0, tm.getPendingReliableProvisionalCount());
        assertEquals(0, tm.getPendingTransactionCount());
        assertEquals(1, sent.size());
        assertEquals(504, sent.get(0).getStatusCode());
        assertEquals(rel.getTo(), sent.get(0).getTo());
    }

    @Test
    void testNonInviteResponseCacheIsBounded() {
        VirtualTimeScheduler scheduler = VirtualTimeScheduler.create();
        SipServerConfiguration cfg = new SipServerConfiguration();
        cfg.setMaxSessions(1000);
        cfg.setTimerJDelayMs(32000);
        SipTransactionManager tm = new SipTransactionManager(cfg, null, SipMetrics.NOOP);
        tm.setTimerScheduler(scheduler);

        for (int i = 0; i < 1200; i++) {
            SipRequest req = SipRequest.builder(SipMethod.OPTIONS, "sip:bob@biloxi.com")
                    .callId("opt-" + i)
                    .cseq(1, SipMethod.OPTIONS)
                    .via("SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bK-opt-" + i)
                    .build();
            req.setTransport(SipTransport.UDP);
            tm.cacheNonInviteResponseIfApplicable(req, SipResponse.ok(req));
        }
        assertTrue(tm.getNonInviteResponseCacheSize() <= 1000,
                "nonInviteResponseCache must be bounded, got: " + tm.getNonInviteResponseCacheSize());
    }
}
