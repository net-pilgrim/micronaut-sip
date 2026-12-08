package net.pilgrim.sip.rtp.codec;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class G722CodecTest {

    @Test
    void testMetadata() {
        G722Codec codec = new G722Codec();
        assertEquals("G722", codec.name());
        assertEquals(9, codec.payloadType());
        assertEquals(8000, codec.clockRate());
        assertEquals(16000, codec.sampleRate());
    }

    @Test
    void testNewInstanceIsolation() {
        G722Codec codec = new G722Codec();
        RtpCodec fresh = codec.newInstance();
        assertNotNull(fresh);
        assertNotSame(codec, fresh);
        assertEquals(codec.name(), fresh.name());
    }

    @Test
    void testSilenceRoundTrip() {
        G722Codec codec = new G722Codec();
        byte[] silence = new byte[640]; // 320 samples (20ms at 16kHz)
        byte[] encoded = codec.encodePcm16Le(silence);
        assertEquals(160, encoded.length);

        byte[] decoded = codec.decodeToPcm16Le(encoded);
        assertEquals(silence.length, decoded.length);
    }

    @Test
    void testSineWaveRoundTrip() {
        G722Codec codec = new G722Codec();
        int numSamples = 320;
        byte[] pcm = new byte[numSamples * 2];
        for (int i = 0; i < numSamples; i++) {
            short sample = (short) (Math.sin(2 * Math.PI * 1000 * i / 16000.0) * 10000);
            pcm[i * 2] = (byte) (sample & 0xFF);
            pcm[i * 2 + 1] = (byte) ((sample >> 8) & 0xFF);
        }

        byte[] encoded = codec.encodePcm16Le(pcm);
        assertNotNull(encoded);
        assertEquals(numSamples / 2, encoded.length);

        byte[] decoded = codec.decodeToPcm16Le(encoded);
        assertEquals(pcm.length, decoded.length);

        // Verify energy preserved / non-zero
        long energy = 0;
        for (int i = 0; i < decoded.length; i += 2) {
            short s = (short) ((decoded[i] & 0xFF) | (decoded[i + 1] << 8));
            energy += s * s;
        }
        assertTrue(energy > 0);
    }
}
