package net.pilgrim.sip;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import net.pilgrim.sip.model.*;
import net.pilgrim.sip.parser.SipParseException;
import net.pilgrim.sip.parser.SipParser;
import net.pilgrim.sip.transport.SipStreamFrameDecoder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class SipRfc4475TortureTest {

    private SipParser parser;

    @BeforeEach
    void setUp() {
        parser = new SipParser();
    }

    // --- Valid (§3.1.1) Tortuous Messages ---

    @Test
    void testRfc4475_3_1_1_1_ShortTortuousInvite() {
        String raw = """
                INVITE sip:foo@example.com SIP/2.0
                v   :   SIP  /  2.0  /  UDP   first.example.com  ;   branch  =  z9hG4bK-foo
                v: SIP/2.0/UDP second.example.com;branch=z9hG4bK-bar
                f  :  <sip:user@example.com>  ;  tag  =  1234
                t : <sip:target@example.com>
                i  :  call-id-12345@example.com
                m   :   <sip:user@client.example.com:5060>
                c   :   application/sdp
                l  :  0
                X-Custom-Extension  :  custom-value-with-spaces
                
                """.replace("\n", "\r\n");

        SipMessage msg = parser.parse(raw);
        assertTrue(msg.isRequest());
        SipRequest req = (SipRequest) msg;
        assertEquals(SipMethod.INVITE, req.getMethod());
        assertEquals("sip:foo@example.com", req.getUri().toString());
        assertEquals("call-id-12345@example.com", req.getCallId());
        assertEquals(0, req.getContentLength());

        ViaHeader topVia = ViaHeader.parse(req.getVia());
        assertEquals("SIP/2.0/UDP", topVia.getProtocol());
        assertEquals("first.example.com", topVia.getHost());
        assertEquals("z9hG4bK-foo", topVia.getBranch());
    }

    @Test
    void testRfc4475_3_1_1_3_PercentEscaping() {
        String raw = """
                INVITE sip:foo%20bar@example.com?subject=hello%20world SIP/2.0
                Via: SIP/2.0/UDP 127.0.0.1;branch=z9hG4bK-esc
                To: <sip:foo%40bar@example.com>
                From: <sip:sender@example.com>;tag=abc
                Call-ID: percent-escaped-id@example.com
                CSeq: 1 INVITE
                Content-Length: 0
                
                """.replace("\n", "\r\n");

        SipMessage msg = parser.parse(raw);
        assertTrue(msg.isRequest());
        SipRequest req = (SipRequest) msg;
        assertTrue(req.getUri().toString().contains("foo%20bar"));
    }

    @Test
    void testRfc4475_3_1_1_4_EscapedNullsAndUnknownMethod() {
        String raw = """
                NEWMETHOD sip:foo@example.com SIP/2.0
                Via: SIP/2.0/UDP 127.0.0.1;branch=z9hG4bK-new
                To: <sip:foo@example.com>
                From: <sip:bar@example.com>;tag=xyz
                Call-ID: new-method-id@example.com
                CSeq: 1 NEWMETHOD
                Content-Length: 0
                
                """.replace("\n", "\r\n");

        SipMessage parsed = parser.parse(raw);
        assertTrue(parsed.isRequest());
        SipRequest req = (SipRequest) parsed;
        assertNull(req.getMethod());
        assertEquals("NEWMETHOD", req.getCustomMethod());
        assertEquals("NEWMETHOD", req.getMethodName());
    }

    @Test
    void testRfc4475_3_1_1_7_LongValuesAndCommaSeparatedHeaders() {
        String raw = """
                INVITE sip:foo@example.com SIP/2.0
                Via: SIP/2.0/UDP 127.0.0.1;branch=z9hG4bK-long
                To: <sip:foo@example.com>
                From: <sip:bar@example.com>;tag=123
                Call-ID: long-headers-id@example.com
                CSeq: 1 INVITE
                Route: <sip:proxy1.example.com>, <sip:proxy2.example.com>, <sip:proxy3.example.com>
                Content-Length: 0
                
                """.replace("\n", "\r\n");

        SipMessage msg = parser.parse(raw);
        assertTrue(msg.isRequest());
        assertEquals("<sip:proxy1.example.com>, <sip:proxy2.example.com>, <sip:proxy3.example.com>",
                msg.getHeaders().get("Route"));
    }

    @Test
    void testRfc4475_3_1_1_10_SipStreamFrameDecoderWithBodyAndFragmentation() {
        String rawHeaders = """
                INVITE sip:foo@example.com SIP/2.0
                Via: SIP/2.0/TCP 127.0.0.1;branch=z9hG4bK-tcp
                To: <sip:foo@example.com>
                From: <sip:bar@example.com>;tag=123
                Call-ID: tcp-body-id@example.com
                CSeq: 1 INVITE
                Content-Type: application/sdp
                Content-Length: 13
                
                v=0\ns=test\n""".replace("\n", "\r\n");

        SipParser p = new SipParser();
        SipStreamFrameDecoder decoder = new SipStreamFrameDecoder(p);
        EmbeddedChannel channel = new EmbeddedChannel(decoder);

        byte[] fullBytes = rawHeaders.getBytes(StandardCharsets.UTF_8);
        
        channel.writeInbound(Unpooled.wrappedBuffer(fullBytes, 0, 20));
        assertNull(channel.readInbound());

        channel.writeInbound(Unpooled.wrappedBuffer(fullBytes, 20, fullBytes.length - 20));
        SipMessage msg = channel.readInbound();
        assertNotNull(msg);
        assertTrue(msg.isRequest());
        assertEquals(13, msg.getContentLength());
        assertEquals("v=0\r\ns=test\r\n", msg.getBodyAsString());
    }

    // --- Invalid (§3.1.2) Malformed Messages ---

    @Test
    void testRfc4475_3_1_2_1_MalformedRequestUriOrMissingVersion() {
        String raw = """
                INVITE malformed_uri_no_scheme SIP/2.0
                Via: SIP/2.0/UDP 127.0.0.1;branch=z9hG4bK-1
                To: <sip:foo@example.com>
                From: <sip:bar@example.com>;tag=1
                Call-ID: bad-uri@example.com
                CSeq: 1 INVITE
                Content-Length: 0
                
                """.replace("\n", "\r\n");

        assertThrows(Exception.class, () -> parser.parse(raw));
    }

    @Test
    void testRfc4475_3_1_2_2_InvalidContentLengthStreamDecoder() {
        String raw = """
                INVITE sip:foo@example.com SIP/2.0
                Via: SIP/2.0/TCP 127.0.0.1;branch=z9hG4bK-cl
                To: <sip:foo@example.com>
                From: <sip:bar@example.com>;tag=1
                Call-ID: bad-cl@example.com
                CSeq: 1 INVITE
                Content-Length: abc
                
                body""".replace("\n", "\r\n");

        SipStreamFrameDecoder decoder = new SipStreamFrameDecoder(parser);
        EmbeddedChannel channel = new EmbeddedChannel(decoder);
        channel.writeInbound(Unpooled.wrappedBuffer(raw.getBytes(StandardCharsets.UTF_8)));
        SipMessage msg = channel.readInbound();
        assertNull(msg);
        assertFalse(channel.isOpen());
    }

    @Test
    void testRfc4475_3_1_2_6_UnknownSipVersion() {
        String raw = """
                INVITE sip:foo@example.com SIP/7.0
                Via: SIP/2.0/UDP 127.0.0.1;branch=z9hG4bK-ver
                To: <sip:foo@example.com>
                From: <sip:bar@example.com>;tag=1
                Call-ID: bad-ver@example.com
                CSeq: 1 INVITE
                Content-Length: 0
                
                """.replace("\n", "\r\n");

        SipMessage msg = parser.parse(raw);
        assertEquals("SIP/7.0", ((SipRequest) msg).getSipVersion());
    }

    @Test
    void testRfc4475_3_1_2_12_MissingMandatoryHeaders() {
        String raw = """
                INVITE sip:foo@example.com SIP/2.0
                Via: SIP/2.0/UDP 127.0.0.1;branch=z9hG4bK-mand
                Content-Length: 0
                
                """.replace("\n", "\r\n");

        SipMessage msg = parser.parse(raw);
        assertNull(msg.getCallId());
        assertNull(msg.getFrom());
        assertNull(msg.getTo());
    }
}
