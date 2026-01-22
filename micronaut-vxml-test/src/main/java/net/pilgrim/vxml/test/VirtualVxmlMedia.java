package net.pilgrim.vxml.test;

import net.pilgrim.vxml.media.VxmlMedia;
import net.pilgrim.vxml.speech.ToneGenerator;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Virtual-time {@link VxmlMedia} implementation that paces 8 kHz PCM-16LE prompts in 20 ms frames,
 * enforces real barge-in cutoff semantics, and captures time-aligned stereo PCM (Left = IVR, Right = Caller).
 */
public final class VirtualVxmlMedia implements VxmlMedia {

    public static final int SAMPLE_RATE = 8000;
    public static final int BYTES_PER_SAMPLE = 2;
    public static final int BYTES_PER_MS = (SAMPLE_RATE * BYTES_PER_SAMPLE) / 1000; // 16 bytes/ms
    public static final int FRAME_MS = 20;
    public static final int FRAME_BYTES = FRAME_MS * BYTES_PER_MS; // 320 bytes per 20 ms frame

    private final VirtualClockScheduler scheduler;
    private final PcmTrack ivrTrack = new PcmTrack();
    private final PcmTrack callerTrack = new PcmTrack();

    private volatile boolean playing = false;
    private volatile boolean bargeInAllowed = false;
    private volatile boolean recording = false;
    private ScheduledFuture<?> activeFrameTask;
    private volatile int lastPromptStartByte = 0;
    private volatile int lastPromptEndByte = 0;

    private Consumer<Character> dtmfListener;
    private Consumer<byte[]> audioInputListener;
    private final ByteArrayOutputStream recordingBuffer = new ByteArrayOutputStream();

    public VirtualVxmlMedia(VirtualClockScheduler scheduler) {
        this.scheduler = scheduler;
    }

    @Override
    public synchronized void playAudio(byte[] pcmAudio, boolean bargeIn, Runnable onFinished) {
        stopAudio();
        if (pcmAudio == null || pcmAudio.length == 0) {
            if (onFinished != null) {
                onFinished.run();
            }
            return;
        }
        this.playing = true;
        this.bargeInAllowed = bargeIn;
        int start = (int) ((scheduler.elapsedMillis() * BYTES_PER_MS / 2) * 2);
        this.lastPromptStartByte = start;
        this.lastPromptEndByte = start;
        paceFrame(pcmAudio, 0, onFinished);
    }

    private synchronized void paceFrame(byte[] pcmAudio, int offset, Runnable onFinished) {
        if (!playing) {
            return;
        }
        int remaining = pcmAudio.length - offset;
        if (remaining <= 0) {
            playing = false;
            bargeInAllowed = false;
            activeFrameTask = null;
            if (onFinished != null) {
                onFinished.run();
            }
            return;
        }

        int chunkLen = Math.min(FRAME_BYTES, remaining);
        long startByte = scheduler.elapsedMillis() * BYTES_PER_MS;
        ivrTrack.write(startByte, pcmAudio, offset, chunkLen);
        this.lastPromptEndByte = Math.max(this.lastPromptEndByte, (int) ((startByte / 2) * 2) + chunkLen);

        long frameDurationMs = Math.max(1L, Math.round((double) chunkLen / BYTES_PER_MS));
        int nextOffset = offset + chunkLen;
        activeFrameTask = scheduler.schedule(
                () -> paceFrame(pcmAudio, nextOffset, onFinished),
                frameDurationMs,
                TimeUnit.MILLISECONDS);
    }

    @Override
    public synchronized void stopAudio() {
        playing = false;
        bargeInAllowed = false;
        if (activeFrameTask != null) {
            activeFrameTask.cancel(false);
            activeFrameTask = null;
        }
    }

    @Override
    public boolean isAudioPlaying() {
        return playing;
    }

    @Override
    public boolean isBargeInAllowed() {
        return bargeInAllowed;
    }

    @Override
    public void setDtmfListener(Consumer<Character> listener) {
        this.dtmfListener = listener;
    }

    @Override
    public void setAudioInputListener(Consumer<byte[]> listener) {
        this.audioInputListener = listener;
    }

    @Override
    public synchronized void startRecording() {
        recordingBuffer.reset();
        recording = true;
    }

    @Override
    public synchronized byte[] stopRecording() {
        recording = false;
        return recordingBuffer.toByteArray();
    }

    @Override
    public boolean isRecording() {
        return recording;
    }

    /**
     * Simulates caller pressing a DTMF digit at the current virtual time, stamping a short tone
     * onto the caller audio channel and notifying the VXML session listener.
     */
    public void injectDtmf(char digit) {
        byte[] tone = ToneGenerator.generateTone(941, 80);
        callerTrack.write(scheduler.elapsedMillis() * BYTES_PER_MS, tone, 0, tone.length);
        if (dtmfListener != null) {
            dtmfListener.accept(digit);
        }
    }

    /**
     * Simulates caller speaking PCM-16LE (8 kHz mono) audio at the current virtual time.
     * Stamps onto the caller channel, appends to any active recording, and forwards to ASR input listener.
     */
    public void injectAudio(byte[] pcmAudio) {
        if (pcmAudio == null || pcmAudio.length == 0) {
            return;
        }
        callerTrack.write(scheduler.elapsedMillis() * BYTES_PER_MS, pcmAudio, 0, pcmAudio.length);
        synchronized (this) {
            if (recording) {
                recordingBuffer.write(pcmAudio, 0, pcmAudio.length);
            }
        }
        if (audioInputListener != null) {
            audioInputListener.accept(pcmAudio);
        }
    }

    /**
     * Stamps a synthetic marker tone on the caller channel for text-level speech injection.
     */
    public void stampCallerSpeechMarker(int durationMs) {
        byte[] marker = ToneGenerator.generateTone(660, Math.max(40, durationMs));
        callerTrack.write(scheduler.elapsedMillis() * BYTES_PER_MS, marker, 0, marker.length);
    }

    public byte[] getIvrAudioPcm() {
        return ivrTrack.toByteArray();
    }

    /**
     * Returns the rendered PCM-16LE slice of the most recently played IVR prompt.
     */
    public byte[] getLastPromptAudioPcm() {
        byte[] all = ivrTrack.toByteArray();
        int from = Math.max(0, Math.min(lastPromptStartByte, all.length));
        int to = Math.max(from, Math.min(lastPromptEndByte, all.length));
        return Arrays.copyOfRange(all, from, to);
    }

    public byte[] getCallerAudioPcm() {
        return callerTrack.toByteArray();
    }

    /**
     * Encodes the captured call as a standard 8 kHz 16-bit stereo WAV (Left = IVR, Right = Caller).
     */
    public byte[] getStereoWavBytes() {
        return encodeStereoWav(ivrTrack.toByteArray(), callerTrack.toByteArray());
    }

    public static byte[] encodeMonoWav(byte[] pcm16Le) {
        byte[] data = pcm16Le != null ? pcm16Le : new byte[0];
        int dataSize = (data.length / 2) * 2;
        ByteBuffer buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(new byte[]{'R', 'I', 'F', 'F'});
        buf.putInt(36 + dataSize);
        buf.put(new byte[]{'W', 'A', 'V', 'E'});
        buf.put(new byte[]{'f', 'm', 't', ' '});
        buf.putInt(16);
        buf.putShort((short) 1);              // PCM
        buf.putShort((short) 1);              // Mono
        buf.putInt(SAMPLE_RATE);              // 8000 Hz
        buf.putInt(SAMPLE_RATE * 2);          // ByteRate
        buf.putShort((short) 2);              // BlockAlign
        buf.putShort((short) 16);             // BitsPerSample
        buf.put(new byte[]{'d', 'a', 't', 'a'});
        buf.putInt(dataSize);
        buf.put(data, 0, dataSize);
        return buf.array();
    }

    public static byte[] encodeStereoWav(byte[] left, byte[] right) {
        int monoBytes = Math.max(left.length, right.length);
        int samples = monoBytes / BYTES_PER_SAMPLE;
        int dataSize = samples * 4; // 2 channels * 2 bytes/sample

        ByteBuffer buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN);
        // RIFF header
        buf.put(new byte[]{'R', 'I', 'F', 'F'});
        buf.putInt(36 + dataSize);
        buf.put(new byte[]{'W', 'A', 'V', 'E'});
        // fmt chunk
        buf.put(new byte[]{'f', 'm', 't', ' '});
        buf.putInt(16);                       // PCM chunk size
        buf.putShort((short) 1);              // AudioFormat = PCM
        buf.putShort((short) 2);              // NumChannels = 2 (stereo)
        buf.putInt(SAMPLE_RATE);              // SampleRate = 8000
        buf.putInt(SAMPLE_RATE * 4);          // ByteRate
        buf.putShort((short) 4);              // BlockAlign
        buf.putShort((short) 16);             // BitsPerSample
        // data chunk
        buf.put(new byte[]{'d', 'a', 't', 'a'});
        buf.putInt(dataSize);

        for (int i = 0; i < samples; i++) {
            int idx = i * 2;
            short l = (idx + 1 < left.length) ? (short) ((left[idx] & 0xFF) | (left[idx + 1] << 8)) : 0;
            short r = (idx + 1 < right.length) ? (short) ((right[idx] & 0xFF) | (right[idx + 1] << 8)) : 0;
            buf.putShort(l);
            buf.putShort(r);
        }
        return buf.array();
    }

    /**
     * Computes basic audio health metrics on the rendered IVR outbound PCM stream.
     */
    public AudioStats computeIvrAudioStats() {
        return computeStats(ivrTrack.toByteArray());
    }

    public static AudioStats computeStats(byte[] pcm) {
        if (pcm == null || pcm.length < 2) {
            return new AudioStats(0, 0, 0, 0, 0);
        }
        int samples = pcm.length / 2;
        long totalMs = (samples * 1000L) / SAMPLE_RATE;
        int peak = 0;
        int clipping = 0;
        int silenceRunSamples = 0;
        int maxSilenceSamples = 0;
        int activeSamples = 0;
        final int silenceThreshold = 64;

        for (int i = 0; i < samples; i++) {
            short sample = (short) ((pcm[i * 2] & 0xFF) | (pcm[i * 2 + 1] << 8));
            int abs = Math.abs(sample == Short.MIN_VALUE ? Short.MAX_VALUE : sample);
            if (abs > peak) {
                peak = abs;
            }
            if (abs >= 32760) {
                clipping++;
            }
            if (abs <= silenceThreshold) {
                silenceRunSamples++;
                if (silenceRunSamples > maxSilenceSamples) {
                    maxSilenceSamples = silenceRunSamples;
                }
            } else {
                silenceRunSamples = 0;
                activeSamples++;
            }
        }
        long activeMs = (activeSamples * 1000L) / SAMPLE_RATE;
        long maxSilenceMs = (maxSilenceSamples * 1000L) / SAMPLE_RATE;
        return new AudioStats(totalMs, activeMs, maxSilenceMs, peak, clipping);
    }

    public record AudioStats(
            long durationMs,
            long activeAudioMs,
            long maxSilenceMs,
            int peakAmplitude,
            int clippingSamples
    ) {}

    private static final class PcmTrack {
        private byte[] buffer = new byte[0];
        private int length = 0;

        synchronized void write(long byteOffset, byte[] data, int srcPos, int len) {
            int offset = (int) Math.max(0L, (byteOffset / 2) * 2); // 16-bit aligned
            int end = offset + len;
            if (end > buffer.length) {
                int newCap = Math.max(end, Math.max(4096, buffer.length * 2));
                buffer = Arrays.copyOf(buffer, newCap);
            }
            System.arraycopy(data, srcPos, buffer, offset, len);
            if (end > length) {
                length = end;
            }
        }

        synchronized byte[] toByteArray() {
            return Arrays.copyOf(buffer, length);
        }
    }
}
