package net.pilgrim.sip.rtp.codec;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AmrCodecTest {

    @Test
    void testAmrRfc4867FramerRoundTrip() {
        // Storage frame: header byte (FT=7 -> 0x0E, Q=1 -> 0x0F) + 10 payload bytes
        byte[] storageFrame = new byte[11];
        storageFrame[0] = (byte) 0x0F; // FT=7, Q=1
        for (int i = 1; i < storageFrame.length; i++) {
            storageFrame[i] = (byte) i;
        }

        byte[] rtpPayload = AmrRfc4867Framer.packOctetAligned(storageFrame);
        assertNotNull(rtpPayload);
        assertEquals(1 + storageFrame.length, rtpPayload.length);
        assertEquals((byte) 0xF0, rtpPayload[0]); // CMR

        byte[] unpacked = AmrRfc4867Framer.unpackOctetAligned(rtpPayload);
        assertArrayEquals(storageFrame, unpacked);
    }

    @Test
    void testNativeAvailabilityChecks() {
        assertDoesNotThrow(AmrNbCodec::isNativeAvailable);
        assertDoesNotThrow(AmrWbCodec::isNativeAvailable);
    }

    @Test
    void testRtpCodecRegistryStandardDefaults() {
        RtpCodecRegistry registry = RtpCodecRegistry.withStandardDefaults();
        assertNotNull(registry.findByPayloadType(0).orElse(null)); // PCMU
        assertNotNull(registry.findByPayloadType(8).orElse(null)); // PCMA
        assertNotNull(registry.findByPayloadType(9).orElse(null)); // G.722
    }

    @Test
    void testAmrNbRoundTripIfAvailable() {
        Assumptions.assumeTrue(AmrNbCodec.isNativeAvailable(), "AMR-NB native library not available");

        try (AmrNbCodec codec = new AmrNbCodec()) {
            assertEquals("AMR", codec.name());
            assertEquals(96, codec.payloadType());
            assertEquals(8000, codec.clockRate());
            assertEquals(8000, codec.sampleRate());

            byte[] pcm = new byte[320]; // 160 samples of silence
            byte[] encoded = codec.encodePcm16Le(pcm);
            assertNotNull(encoded);
            assertTrue(encoded.length > 0);

            byte[] decoded = codec.decodeToPcm16Le(encoded);
            assertEquals(320, decoded.length);
        }
    }

    @Test
    void testAmrWbRoundTripIfAvailable() {
        Assumptions.assumeTrue(AmrWbCodec.isNativeAvailable(), "AMR-WB native library not available");

        try (AmrWbCodec codec = new AmrWbCodec()) {
            assertEquals("AMR-WB", codec.name());
            assertEquals(97, codec.payloadType());
            assertEquals(16000, codec.clockRate());
            assertEquals(16000, codec.sampleRate());

            byte[] pcm = new byte[640]; // 320 samples of silence
            byte[] encoded = codec.encodePcm16Le(pcm);
            assertNotNull(encoded);
            assertTrue(encoded.length > 0);

            byte[] decoded = codec.decodeToPcm16Le(encoded);
            assertEquals(640, decoded.length);
        }
    }
}
