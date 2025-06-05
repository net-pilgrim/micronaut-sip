package net.pilgrim.sip;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.EncoderException;
import io.netty.util.ResourceLeakDetector;
import net.pilgrim.sip.model.SipHeaders;
import net.pilgrim.sip.model.SipMethod;
import net.pilgrim.sip.model.SipRequest;
import net.pilgrim.sip.model.SipResponse;
import net.pilgrim.sip.parser.SipEncoder;
import net.pilgrim.sip.parser.SipParser;
import net.pilgrim.sip.transport.SipDatagramCodec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class SipEncoderTest {

    private SipEncoder encoder;
    private SipParser parser;

    @BeforeEach
    void setUp() {
        encoder = new SipEncoder();
        parser = new SipParser();
    }

    @Test
    void testEncodeAndDecodeRequest() {
        SipRequest req = SipRequest.builder(SipMethod.INVITE, "sip:bob@biloxi.com")
                .from("<sip:alice@atlanta.com>;tag=12345")
                .to("<sip:bob@biloxi.com>")
                .callId("my-call-id-1")
                .cseq(1, SipMethod.INVITE)
                .via("SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bKxyz")
                .contentType("application/sdp")
                .body("v=0\r\no=alice...")
                .build();

        byte[] encoded = encoder.encode(req);
        assertNotNull(encoded);

        SipRequest parsed = (SipRequest) parser.parse(encoded);
        assertEquals(SipMethod.INVITE, parsed.getMethod());
        assertEquals("sip:bob@biloxi.com", parsed.getUri().toString());
        assertEquals("<sip:alice@atlanta.com>;tag=12345", parsed.getFrom());
        assertEquals("<sip:bob@biloxi.com>", parsed.getTo());
        assertEquals("my-call-id-1", parsed.getCallId());
        assertEquals("1 INVITE", parsed.getCSeq());
        assertEquals("application/sdp", parsed.getContentType());
        assertEquals("v=0\r\no=alice...", parsed.getBodyAsString());
        assertEquals("v=0\r\no=alice...".length(), parsed.getContentLength());
    }

    @Test
    void testCreateResponseRfc3261Compliance() {
        SipRequest req = SipRequest.builder(SipMethod.INVITE, "sip:bob@biloxi.com")
                .from("<sip:alice@atlanta.com>;tag=caller-tag")
                .to("<sip:bob@biloxi.com>")
                .callId("call-abc-123")
                .cseq(10, SipMethod.INVITE)
                .via("SIP/2.0/UDP proxy1.com;branch=z9hG4bKp1")
                .via("SIP/2.0/UDP client.com;branch=z9hG4bKc1")
                .build();

        // 100 Trying should NOT add To tag if not present
        SipResponse trying = req.createResponse(100);
        assertEquals("<sip:bob@biloxi.com>", trying.getTo());
        assertEquals(2, trying.getHeaders().getVias().size());
        assertEquals("SIP/2.0/UDP proxy1.com;branch=z9hG4bKp1", trying.getHeaders().getVias().get(0));
        assertEquals("SIP/2.0/UDP client.com;branch=z9hG4bKc1", trying.getHeaders().getVias().get(1));

        // 200 OK MUST add To tag if not present
        SipResponse ok = req.createResponse(200);
        assertTrue(ok.getTo().contains("tag="));
        assertEquals(req.getFrom(), ok.getFrom());
        assertEquals(req.getCallId(), ok.getCallId());
        assertEquals(req.getCSeq(), ok.getCSeq());
        assertEquals(2, ok.getHeaders().getVias().size());
        assertEquals(0, ok.getContentLength());
    }

    @Test
    void testRejectsCrlfInjectionInHeadersAndStartLine() {
        SipRequest badHeaderVal = SipRequest.builder(SipMethod.MESSAGE, "sip:bob@biloxi.com")
                .from("<sip:alice@atlanta.com>;tag=1")
                .to("<sip:bob@biloxi.com>")
                .callId("crlf-test-1")
                .cseq(1, SipMethod.MESSAGE)
                .via("SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bK1")
                .header("X-Custom", "ok\r\nInjected: evil")
                .build();
        assertThrows(IllegalArgumentException.class, () -> encoder.encode(badHeaderVal));

        SipRequest badHeaderName = SipRequest.builder(SipMethod.MESSAGE, "sip:bob@biloxi.com")
                .from("<sip:alice@atlanta.com>;tag=1")
                .to("<sip:bob@biloxi.com>")
                .callId("crlf-test-2")
                .cseq(1, SipMethod.MESSAGE)
                .via("SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bK2")
                .header("X-Bad\nName", "val")
                .build();
        assertThrows(IllegalArgumentException.class, () -> encoder.encode(badHeaderName));

        SipResponse badReason = badHeaderVal.createResponse(200, "OK\r\nX-Injected: yes");
        badReason.getHeaders().remove("X-Custom");
        assertThrows(IllegalArgumentException.class, () -> encoder.encode(badReason));
    }

    @Test
    void testEncodeDoesNotMutateMessageHeaders() {
        SipRequest req = SipRequest.builder(SipMethod.MESSAGE, "sip:bob@biloxi.com")
                .from("<sip:alice@atlanta.com>;tag=1")
                .to("<sip:bob@biloxi.com>")
                .callId("no-mutate-1")
                .cseq(1, SipMethod.MESSAGE)
                .via("SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bK3")
                .body("hello")
                .build();
        req.getHeaders().remove(SipHeaders.CONTENT_LENGTH);
        assertFalse(req.getHeaders().contains(SipHeaders.CONTENT_LENGTH));

        String wire = encoder.encodeToString(req);
        assertTrue(wire.contains("Content-Length: 5\r\n"));
        assertFalse(req.getHeaders().contains(SipHeaders.CONTENT_LENGTH),
                "SipEncoder.encode must not mutate SipHeaders");
    }

    @Test
    void testSipDatagramCodecReleasesByteBufOnEncodeFailure() {
        ResourceLeakDetector.Level previous = ResourceLeakDetector.getLevel();
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
        try {
            AtomicReference<ByteBuf> allocated = new AtomicReference<>();
            SipEncoder failingEncoder = new SipEncoder() {
                @Override
                public void encode(net.pilgrim.sip.model.SipMessage message, ByteBuf out) {
                    allocated.set(out);
                    throw new IllegalArgumentException("simulated encode failure");
                }
            };
            EmbeddedChannel channel = new EmbeddedChannel(new SipDatagramCodec(parser, failingEncoder));
            channel.config().setAllocator(PooledByteBufAllocator.DEFAULT);

            SipRequest req = SipRequest.builder(SipMethod.OPTIONS, "sip:bob@biloxi.com")
                    .from("<sip:alice@atlanta.com>;tag=1")
                    .to("<sip:bob@biloxi.com>")
                    .callId("leak-test-1")
                    .cseq(1, SipMethod.OPTIONS)
                    .via("SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bK4")
                    .remoteAddress(new InetSocketAddress("127.0.0.1", 5060))
                    .build();

            assertThrows(EncoderException.class, () -> channel.writeOutbound(req));
            assertNull(channel.readOutbound());
            assertNotNull(allocated.get());
            assertEquals(0, allocated.get().refCnt(), "Allocated ByteBuf must be released on encode failure");
            channel.finishAndReleaseAll();
        } finally {
            ResourceLeakDetector.setLevel(previous);
        }
    }
}
