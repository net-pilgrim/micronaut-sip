package net.pilgrim.sip;

import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import net.pilgrim.sip.model.SipMessage;
import net.pilgrim.sip.model.SipTransport;
import net.pilgrim.sip.parser.SipParser;
import net.pilgrim.sip.transport.SipStreamFrameDecoder;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class SipStreamFrameDecoderTest {

    @Test
    void testOversizedStreamWithoutCrlfClosesChannel() {
        SipParser parser = new SipParser();
        SipStreamFrameDecoder decoder = new SipStreamFrameDecoder(parser, SipTransport.TCP);
        EmbeddedChannel channel = new EmbeddedChannel(decoder);

        // Feed more than max message size bytes without any CRLF delimiter
        int oversizedSize = parser.getMaxMessageSizeBytes() + 100;
        byte[] largeData = new byte[oversizedSize];
        for (int i = 0; i < largeData.length; i++) {
            largeData[i] = 'A';
        }

        channel.writeInbound(Unpooled.wrappedBuffer(largeData));

        assertFalse(channel.isOpen(), "Channel should be closed when header block exceeds max size without CRLF");
    }

    @Test
    void testNegativeOrOverflowContentLengthClosesChannel() {
        SipParser parser = new SipParser();
        SipStreamFrameDecoder decoder = new SipStreamFrameDecoder(parser, SipTransport.TCP);
        EmbeddedChannel channel = new EmbeddedChannel(decoder);

        String badHeader = "MESSAGE sip:bob@example.com SIP/2.0\r\nContent-Length: 2147483647\r\n\r\n";
        channel.writeInbound(Unpooled.copiedBuffer(badHeader, StandardCharsets.UTF_8));

        assertFalse(channel.isOpen(), "Channel should close when Content-Length causes overflow or exceeds limits without crashing");
    }

    @Test
    void testTlsTransportPropagation() {
        SipParser parser = new SipParser();
        SipStreamFrameDecoder decoder = new SipStreamFrameDecoder(parser, SipTransport.TLS);
        EmbeddedChannel channel = new EmbeddedChannel(decoder);

        String validMsg = "MESSAGE sip:bob@example.com SIP/2.0\r\n" +
                "Via: SIP/2.0/TLS client.example.com:5060;branch=z9hG4bK776\r\n" +
                "To: <sip:bob@example.com>\r\n" +
                "From: <sip:alice@example.com>;tag=19283\r\n" +
                "Call-ID: a84b4c76e66710@pc33.example.com\r\n" +
                "CSeq: 314159 MESSAGE\r\n" +
                "Content-Length: 4\r\n\r\n1234";
        channel.writeInbound(Unpooled.copiedBuffer(validMsg, StandardCharsets.UTF_8));

        SipMessage msg = channel.readInbound();
        assertNotNull(msg, "Should decode complete message");
        assertEquals(SipTransport.TLS, msg.getTransport(), "Transport must be set to TLS");
    }

    @Test
    void testFragmentedTcpDeliveryWithKeepAlive() {
        SipParser parser = new SipParser();
        SipStreamFrameDecoder decoder = new SipStreamFrameDecoder(parser, SipTransport.TCP);
        EmbeddedChannel channel = new EmbeddedChannel(decoder);

        String raw = "\r\n\r\nOPTIONS sip:server SIP/2.0\r\n" +
                "Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-frag\r\n" +
                "To: <sip:server>\r\n" +
                "From: <sip:client>;tag=123\r\n" +
                "Call-ID: frag-call-id\r\n" +
                "CSeq: 1 OPTIONS\r\n" +
                "Content-Length: 2\r\n\r\nAB";

        byte[] bytes = raw.getBytes(StandardCharsets.UTF_8);
        int split = 25;

        channel.writeInbound(Unpooled.wrappedBuffer(bytes, 0, split));
        assertNull(channel.readInbound(), "Should not decode incomplete fragment yet");

        channel.writeInbound(Unpooled.wrappedBuffer(bytes, split, bytes.length - split));
        SipMessage msg = channel.readInbound();
        assertNotNull(msg, "Should decode fragmented TCP message cleanly");
        assertEquals(SipTransport.TCP, msg.getTransport());
        assertEquals("frag-call-id", msg.getCallId());
    }

    @Test
    void testMissingContentLengthOnStreamClosesChannel() {
        SipParser parser = new SipParser();
        EmbeddedChannel channel = new EmbeddedChannel(new SipStreamFrameDecoder(parser, SipTransport.TCP));

        String missingCl = "OPTIONS sip:server SIP/2.0\r\n" +
                "Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-nocl\r\n" +
                "To: <sip:server>\r\n" +
                "From: <sip:client>;tag=1\r\n" +
                "Call-ID: no-cl\r\n" +
                "CSeq: 1 OPTIONS\r\n\r\n";

        channel.writeInbound(Unpooled.copiedBuffer(missingCl, StandardCharsets.UTF_8));
        assertNull(channel.readInbound());
        assertFalse(channel.isOpen(), "Stream transport MUST reject missing Content-Length (RFC 3261 §18.3)");
    }

    @Test
    void testDuplicateContentLengthClosesChannel() {
        SipParser parser = new SipParser();
        EmbeddedChannel channel = new EmbeddedChannel(new SipStreamFrameDecoder(parser, SipTransport.TCP));

        String smuggled = "MESSAGE sip:bob@example.com SIP/2.0\r\n" +
                "Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-dup\r\n" +
                "To: <sip:bob@example.com>\r\n" +
                "From: <sip:alice@example.com>;tag=1\r\n" +
                "Call-ID: dup-cl\r\n" +
                "CSeq: 1 MESSAGE\r\n" +
                "Content-Length: 0\r\n" +
                "l: 4\r\n\r\nBODY";

        channel.writeInbound(Unpooled.copiedBuffer(smuggled, StandardCharsets.UTF_8));
        assertNull(channel.readInbound());
        assertFalse(channel.isOpen(), "Duplicate Content-Length headers must be rejected to prevent smuggling");
    }

    @Test
    void testFoldedContentLengthAndByteByByteDelivery() {
        SipParser parser = new SipParser();
        EmbeddedChannel channel = new EmbeddedChannel(new SipStreamFrameDecoder(parser, SipTransport.TCP));

        String raw = "MESSAGE sip:bob@example.com SIP/2.0\r\n" +
                "Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-fold\r\n" +
                "To: <sip:bob@example.com>\r\n" +
                "From: <sip:alice@example.com>;tag=1\r\n" +
                "Call-ID: fold-cl\r\n" +
                "CSeq: 1 MESSAGE\r\n" +
                "Content-Length:\r\n" +
                " 5\r\n\r\nHELLO";

        byte[] bytes = raw.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < bytes.length - 1; i++) {
            channel.writeInbound(Unpooled.wrappedBuffer(new byte[]{bytes[i]}));
            assertNull(channel.readInbound());
        }
        channel.writeInbound(Unpooled.wrappedBuffer(new byte[]{bytes[bytes.length - 1]}));

        SipMessage msg = channel.readInbound();
        assertNotNull(msg, "Folded Content-Length delivered byte-by-byte should decode cleanly");
        assertEquals("HELLO", msg.getBodyAsString());
    }
}
