package net.pilgrim.vxml.speech;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Utility for generating standard PCM-16LE 8 kHz mono tones for prompt audio and audible cues.
 */
public final class ToneGenerator {

    public static final int MAX_TONE_DURATION_MS = 60_000;
    public static final int MIN_FREQUENCY_HZ = 0;
    public static final int MAX_FREQUENCY_HZ = 4000;

    private ToneGenerator() {}

    /**
     * Generates a 16-bit mono PCM-16LE sine wave at 8000 Hz.
     *
     * @param frequencyHz frequency in Hertz (clamped to [0, 4000])
     * @param durationMs duration in milliseconds (clamped to [0, 60000])
     * @return 8000 Hz, 16-bit mono PCM-16LE signed byte array
     */
    public static byte[] generateTone(int frequencyHz, int durationMs) {
        long clampedMs = Math.max(0L, Math.min(MAX_TONE_DURATION_MS, durationMs));
        int clampedFreq = Math.max(MIN_FREQUENCY_HZ, Math.min(MAX_FREQUENCY_HZ, frequencyHz));
        int sampleRate = 8000;
        int numSamples = (int) ((sampleRate * clampedMs) / 1000L);
        ByteBuffer buffer = ByteBuffer.allocate(numSamples * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < numSamples; i++) {
            double angle = 2.0 * Math.PI * i * clampedFreq / sampleRate;
            short sample = (short) (Math.sin(angle) * 16000);
            buffer.putShort(sample);
        }
        return buffer.array();
    }
}
