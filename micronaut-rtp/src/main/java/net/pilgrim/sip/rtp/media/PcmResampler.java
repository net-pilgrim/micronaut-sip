package net.pilgrim.sip.rtp.media;

/**
 * Lightweight, zero-dependency resampler for signed 16-bit little-endian mono PCM audio.
 */
public final class PcmResampler {

    private PcmResampler() {
    }

    public static byte[] resample(byte[] pcm16Le, int fromRate, int toRate) {
        if (pcm16Le == null) {
            return null;
        }
        if (pcm16Le.length == 0 || fromRate == toRate) {
            return pcm16Le;
        }
        short[] samples = bytesToShorts(pcm16Le);
        short[] resampled = resample(samples, fromRate, toRate);
        return shortsToBytes(resampled);
    }

    public static short[] resample(short[] samples, int fromRate, int toRate) {
        if (samples == null) {
            return null;
        }
        if (samples.length == 0 || fromRate == toRate) {
            return samples;
        }
        if (fromRate <= 0 || toRate <= 0) {
            throw new IllegalArgumentException("Sample rates must be positive: fromRate=" + fromRate + ", toRate=" + toRate);
        }

        short[] processed = samples;
        // Apply lightweight 3-tap low-pass filter [0.25, 0.5, 0.25] before decimation if downsampling
        if (toRate < fromRate) {
            processed = lowPassFilter(samples);
        }

        int inLen = processed.length;
        double ratio = (double) toRate / (double) fromRate;
        int outLen = (int) Math.round(inLen * ratio);
        if (outLen <= 0) {
            outLen = 1;
        }

        short[] out = new short[outLen];
        for (int i = 0; i < outLen; i++) {
            double srcIdx = i / ratio;
            int idxLow = (int) Math.floor(srcIdx);
            int idxHigh = idxLow + 1;
            double frac = srcIdx - idxLow;

            double sampleLow = idxLow >= 0 && idxLow < inLen ? processed[idxLow] : 0;
            double sampleHigh = idxHigh >= 0 && idxHigh < inLen ? processed[idxHigh] : sampleLow;

            double interp = sampleLow + frac * (sampleHigh - sampleLow);
            out[i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(interp)));
        }
        return out;
    }

    private static short[] lowPassFilter(short[] in) {
        int len = in.length;
        short[] out = new short[len];
        for (int i = 0; i < len; i++) {
            double prev = i > 0 ? in[i - 1] : in[i];
            double curr = in[i];
            double next = i < len - 1 ? in[i + 1] : in[i];
            double filtered = 0.25 * prev + 0.5 * curr + 0.25 * next;
            out[i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(filtered)));
        }
        return out;
    }

    private static short[] bytesToShorts(byte[] b) {
        int len = b.length / 2;
        short[] s = new short[len];
        for (int i = 0; i < len; i++) {
            int low = b[i * 2] & 0xFF;
            int high = b[i * 2 + 1];
            s[i] = (short) ((high << 8) | low);
        }
        return s;
    }

    private static byte[] shortsToBytes(short[] s) {
        byte[] b = new byte[s.length * 2];
        for (int i = 0; i < s.length; i++) {
            b[i * 2] = (byte) (s[i] & 0xFF);
            b[i * 2 + 1] = (byte) ((s[i] >> 8) & 0xFF);
        }
        return b;
    }
}
