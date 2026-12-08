package net.pilgrim.sip.rtp.media;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PcmResamplerTest {

    @Test
    void testIdentity() {
        short[] samples = new short[]{100, 200, 300, 400};
        short[] resampled = PcmResampler.resample(samples, 8000, 8000);
        assertArrayEquals(samples, resampled);

        byte[] bytes = new byte[]{1, 2, 3, 4};
        byte[] resampledBytes = PcmResampler.resample(bytes, 8000, 8000);
        assertArrayEquals(bytes, resampledBytes);
    }

    @Test
    void testEmptyInput() {
        assertArrayEquals(new short[0], PcmResampler.resample(new short[0], 8000, 16000));
        assertArrayEquals(new byte[0], PcmResampler.resample(new byte[0], 8000, 16000));
        assertNull(PcmResampler.resample((short[]) null, 8000, 16000));
        assertNull(PcmResampler.resample((byte[]) null, 8000, 16000));
    }

    @Test
    void testUpsampling() {
        short[] samples = new short[]{100, 300};
        // 8000 -> 16000 (2x length)
        short[] resampled2x = PcmResampler.resample(samples, 8000, 16000);
        assertEquals(4, resampled2x.length);

        // 8000 -> 48000 (6x length)
        short[] resampled6x = PcmResampler.resample(samples, 8000, 48000);
        assertEquals(12, resampled6x.length);
    }

    @Test
    void testDownsampling() {
        short[] samples = new short[]{100, 200, 300, 400, 500, 600};
        // 16000 -> 8000 (half length)
        short[] resampled16To8 = PcmResampler.resample(samples, 16000, 8000);
        assertEquals(3, resampled16To8.length);

        // 48000 -> 8000 (1/6 length)
        short[] samples48k = new short[48];
        short[] resampled48To8 = PcmResampler.resample(samples48k, 48000, 8000);
        assertEquals(8, resampled48To8.length);
    }

    @Test
    void testSineWaveRoundTripAndRms() {
        int rate = 8000;
        int durationSamples = 800; // 100ms at 8kHz
        short[] sine8k = new short[durationSamples];
        for (int i = 0; i < durationSamples; i++) {
            sine8k[i] = (short) (10000.0 * Math.sin(2.0 * Math.PI * 1000.0 * i / rate));
        }

        // Round-trip: 8000 -> 16000 -> 8000
        short[] up = PcmResampler.resample(sine8k, 8000, 16000);
        short[] down = PcmResampler.resample(up, 16000, 8000);

        assertEquals(sine8k.length, down.length);

        double rmsOriginal = calculateRms(sine8k);
        double rmsRoundTrip = calculateRms(down);

        assertTrue(rmsOriginal > 1000.0, "Original RMS should be significant");
        assertTrue(rmsRoundTrip > 1000.0, "Round-trip RMS should preserve non-zero energy");
        assertTrue(Math.abs(rmsOriginal - rmsRoundTrip) / rmsOriginal < 0.25, "RMS should be reasonably close");
    }

    private static double calculateRms(short[] samples) {
        long sum = 0;
        for (short s : samples) {
            sum += (long) s * s;
        }
        return Math.sqrt((double) sum / samples.length);
    }
}
