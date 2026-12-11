package net.pilgrim.vxml.runtime;

import java.io.ByteArrayOutputStream;
import java.util.List;

/**
 * Pure-Java 8000 Hz 16-bit mono PCM-16LE audio processing utilities for
 * VoiceXML 3.0 Media Module ({@code <media>}), Parseq Module ({@code <par>}/{@code <seq>}),
 * and Builtin SSML Module ({@code <break>}/{@code <say-as>}).
 */
public final class VxmlAudioProcessor {

    public static final int SAMPLE_RATE_HZ = 8000;
    public static final int BYTES_PER_SAMPLE = 2;
    public static final int BYTES_PER_MS = (SAMPLE_RATE_HZ * BYTES_PER_SAMPLE) / 1000; // 16 bytes/ms

    private VxmlAudioProcessor() {
    }

    /**
     * Mixes multiple PCM-16LE tracks concurrently with 16-bit saturation (used by VoiceXML 3.0 {@code <par>}).
     */
    public static byte[] mixPcmTracks(List<byte[]> tracks) {
        if (tracks == null || tracks.isEmpty()) {
            return new byte[0];
        }
        int maxLen = 0;
        for (byte[] track : tracks) {
            if (track != null && track.length > maxLen) {
                maxLen = track.length;
            }
        }
        maxLen = (maxLen / 2) * 2;
        if (maxLen == 0) {
            return new byte[0];
        }

        byte[] mixed = new byte[maxLen];
        for (int i = 0; i < maxLen; i += 2) {
            int sum = 0;
            for (byte[] track : tracks) {
                if (track != null && i + 1 < track.length) {
                    short sample = (short) ((track[i] & 0xFF) | (track[i + 1] << 8));
                    sum += sample;
                }
            }
            if (sum > Short.MAX_VALUE) sum = Short.MAX_VALUE;
            if (sum < Short.MIN_VALUE) sum = Short.MIN_VALUE;
            mixed[i] = (byte) (sum & 0xFF);
            mixed[i + 1] = (byte) ((sum >> 8) & 0xFF);
        }
        return mixed;
    }

    /**
     * Applies {@code clipBegin} and {@code clipEnd} millisecond slicing to PCM-16LE audio.
     */
    public static byte[] applyClip(byte[] pcm, long clipBeginMs, long clipEndMs) {
        if (pcm == null || pcm.length == 0) {
            return new byte[0];
        }
        int startByte = (int) Math.min(pcm.length, Math.max(0L, clipBeginMs) * BYTES_PER_MS);
        startByte = (startByte / 2) * 2;

        int endByte = pcm.length;
        if (clipEndMs >= 0) {
            endByte = (int) Math.min(pcm.length, clipEndMs * BYTES_PER_MS);
            endByte = (endByte / 2) * 2;
        }
        if (endByte <= startByte) {
            return new byte[0];
        }
        if (startByte == 0 && endByte == pcm.length) {
            return pcm;
        }
        byte[] sliced = new byte[endByte - startByte];
        System.arraycopy(pcm, startByte, sliced, 0, sliced.length);
        return sliced;
    }

    /**
     * Applies decibel volume gain scaling ({@code soundLevel}) to PCM-16LE samples.
     */
    public static byte[] applyGainDb(byte[] pcm, double gainDb) {
        if (pcm == null || pcm.length == 0 || Math.abs(gainDb) < 0.001) {
            return pcm != null ? pcm : new byte[0];
        }
        double factor = Math.pow(10.0, gainDb / 20.0);
        int len = (pcm.length / 2) * 2;
        byte[] out = new byte[len];
        for (int i = 0; i < len; i += 2) {
            short sample = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
            int scaled = (int) Math.round(sample * factor);
            if (scaled > Short.MAX_VALUE) scaled = Short.MAX_VALUE;
            if (scaled < Short.MIN_VALUE) scaled = Short.MIN_VALUE;
            out[i] = (byte) (scaled & 0xFF);
            out[i + 1] = (byte) ((scaled >> 8) & 0xFF);
        }
        return out;
    }

    /**
     * Resamples PCM-16LE audio by playback speed multiplier ({@code speed > 1.0} = faster/shorter).
     */
    public static byte[] applySpeed(byte[] pcm, double speed) {
        if (pcm == null || pcm.length < 2 || speed <= 0.0 || Math.abs(speed - 1.0) < 0.001) {
            return pcm != null ? pcm : new byte[0];
        }
        int inSamples = pcm.length / 2;
        int outSamples = Math.max(1, (int) Math.round(inSamples / speed));
        byte[] out = new byte[outSamples * 2];
        for (int i = 0; i < outSamples; i++) {
            int srcIdx = Math.min(inSamples - 1, (int) Math.floor(i * speed));
            out[i * 2] = pcm[srcIdx * 2];
            out[i * 2 + 1] = pcm[srcIdx * 2 + 1];
        }
        return out;
    }

    /**
     * Repeats a PCM buffer {@code repeatCount} times.
     */
    public static byte[] applyRepeat(byte[] pcm, int repeatCount) {
        if (pcm == null || pcm.length == 0 || repeatCount <= 1) {
            return pcm != null ? pcm : new byte[0];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(pcm.length * repeatCount);
        for (int i = 0; i < repeatCount; i++) {
            out.writeBytes(pcm);
        }
        return out.toByteArray();
    }

    /**
     * Generates zero-filled PCM-16LE silence frames for the given duration in milliseconds.
     */
    public static byte[] generateSilenceMs(long durationMs) {
        if (durationMs <= 0) {
            return new byte[0];
        }
        int bytes = (int) Math.min(Integer.MAX_VALUE / 2, durationMs * BYTES_PER_MS);
        bytes = (bytes / 2) * 2;
        return new byte[bytes];
    }

    /**
     * Parses W3C SSML {@code <break time="..." strength="..."/>} duration into milliseconds.
     */
    public static long parseBreakDurationMs(String timeAttr, String strengthAttr) {
        if (timeAttr != null && !timeAttr.isBlank()) {
            return net.pilgrim.vxml.ast.VxmlRecord.parseDuration(timeAttr, 250L);
        }
        if (strengthAttr == null || strengthAttr.isBlank()) {
            return 250L;
        }
        return switch (strengthAttr.trim().toLowerCase()) {
            case "none" -> 0L;
            case "x-weak" -> 100L;
            case "weak" -> 200L;
            case "medium" -> 400L;
            case "strong" -> 700L;
            case "x-strong" -> 1000L;
            default -> 250L;
        };
    }

    /**
     * Formats text according to W3C SSML {@code <say-as interpret-as="...">}.
     */
    public static String formatSayAs(String text, String interpretAs) {
        if (text == null || text.isBlank() || interpretAs == null || interpretAs.isBlank()) {
            return text != null ? text : "";
        }
        String trimmed = text.trim();
        return switch (interpretAs.trim().toLowerCase()) {
            case "digits", "characters", "spell-out", "telephone" -> {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < trimmed.length(); i++) {
                    char c = trimmed.charAt(i);
                    if (!Character.isWhitespace(c)) {
                        if (sb.length() > 0) sb.append(' ');
                        sb.append(c);
                    }
                }
                yield sb.toString();
            }
            default -> trimmed;
        };
    }
}
