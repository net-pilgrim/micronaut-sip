package net.pilgrim.sip.router;

import net.pilgrim.sip.config.SipServerConfiguration;
import net.pilgrim.sip.metrics.SipMetrics;
import net.pilgrim.sip.model.SipRequest;
import net.pilgrim.sip.model.SipResponse;
import net.pilgrim.sip.model.SipUri;
import net.pilgrim.sip.model.SipMethod;
import org.junit.jupiter.api.Test;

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
}
