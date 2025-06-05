package net.pilgrim.sip;

import net.pilgrim.sip.model.SipHeaders;
import net.pilgrim.sip.model.SipUri;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SipModelAndTransactionTest {

    @Test
    void testSipUriParsingAndFormatting() {
        // Standard sip/sips and complex URI with parameters, headers, IPv6
        SipUri uri1 = SipUri.parse("sip:alice@example.com:5060;transport=udp");
        assertEquals("sip", uri1.getScheme());
        assertEquals("alice", uri1.getUser());
        assertEquals("example.com", uri1.getHost());
        assertEquals(5060, uri1.getPort());
        assertEquals("udp", uri1.getParameter("transport"));

        SipUri uri2 = SipUri.parse("sips:bob:secret@[2001:db8::1]:5061;transport=tls;lr?Subject=hi&foo=bar");
        assertEquals("sips", uri2.getScheme());
        assertEquals("bob", uri2.getUser());
        assertEquals("secret", uri2.getPassword());
        assertEquals("2001:db8::1", uri2.getHost());
        assertEquals(5061, uri2.getPort());
        assertEquals("tls", uri2.getParameter("transport"));
        assertEquals("", uri2.getParameter("lr"));
        assertEquals("hi", uri2.getHeaders().get("Subject"));
        assertEquals("bar", uri2.getHeaders().get("foo"));
    }

    @Test
    void testSipUriEdgeCases() {
        assertThrows(IllegalArgumentException.class, () -> SipUri.parse(null));
        assertThrows(IllegalArgumentException.class, () -> SipUri.parse("invaliduri"));
        assertThrows(IllegalArgumentException.class, () -> SipUri.parse("http://example.com"));

        SipUri extracted = SipUri.extractUri("\"Alice Smith\" <sip:alice@example.com>;tag=abc");
        assertNotNull(extracted);
        assertEquals("alice@example.com", extracted.getUser() + "@" + extracted.getHost());

        assertNull(SipUri.extractUri(null));
        assertNull(SipUri.extractUri("   "));

        SipUri simple = new SipUri("user", "host.com");
        assertEquals("user@host.com", simple.getUser() + "@" + simple.getHost());
        assertEquals(-1, simple.getPort());

        SipUri uriA = SipUri.parse("sip:user@host:5060");
        SipUri uriB = SipUri.parse("sip:user@host:5060");
        assertEquals(uriA, uriB);
        assertEquals(uriA.hashCode(), uriB.hashCode());
        assertNotEquals(uriA, null);
        assertNotEquals(uriA, "string");
        assertEquals(uriA.toString(), SipUri.parse(uriA.toString()).toString());
    }

    @Test
    void testSipHeadersCompactAndOperations() {
        SipHeaders headers = new SipHeaders();
        // Compact aliases
        headers.add("v", "SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bK-1");
        headers.add("f", "\"Alice\" <sip:alice@example.com>;tag=123");
        headers.add("t", "<sip:bob@example.com>");
        headers.add("i", "call-id-123@127.0.0.1");
        headers.add("c", "application/sdp");
        headers.add("l", "150");

        assertEquals("SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bK-1", headers.getVia());
        assertEquals("\"Alice\" <sip:alice@example.com>;tag=123", headers.getFrom());
        assertEquals("<sip:bob@example.com>", headers.getTo());
        assertEquals("call-id-123@127.0.0.1", headers.getCallId());
        assertEquals("application/sdp", headers.getContentType());
        assertEquals(150, headers.getContentLength());

        // Multi-value Via
        headers.add("Via", "SIP/2.0/UDP 10.0.0.1:5060;branch=z9hG4bK-2");
        List<String> vias = headers.getVias();
        assertEquals(2, vias.size());

        // Case-insensitivity and invalid number fallbacks
        headers.set("content-length", "invalid");
        assertEquals(0, headers.getContentLength());
        headers.set("max-forwards", "bad");
        assertEquals(70, headers.getMaxForwards());

        headers.remove("Call-ID");
        assertNull(headers.getCallId());
        assertFalse(headers.contains(null));
        assertNull(headers.get(null));
        assertNull(SipHeaders.normalizeHeaderName(null));
    }
}
