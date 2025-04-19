package net.pilgrim.sip.rtp.codec;

import java.util.Objects;

/**
 * Pure Java ITU-T G.722 64 kbps SB-ADPCM codec.
 * 16 kHz 16-bit LE mono PCM <-> 8-bit G.722 codeword per 2 input samples; 320 samples / 640 bytes PCM <-> 160 bytes G.722 per 20 ms frame.
 */
public final class G722Codec implements RtpCodec {

    private int sbi1 = 0;
    private int sbi2 = 0;

    @Override
    public String name() {
        return "G722";
    }

    @Override
    public int payloadType() {
        return 9;
    }

    @Override
    public int clockRate() {
        return 8000;
    }

    @Override
    public int sampleRate() {
        return 16000;
    }

    @Override
    public RtpCodec newInstance() {
        return new G722Codec();
    }

    @Override
    public byte[] encodePcm16Le(byte[] pcm16Le) {
        Objects.requireNonNull(pcm16Le, "pcm16Le");
        if ((pcm16Le.length & 1) != 0) {
            throw new IllegalArgumentException("PCM 16-bit LE input must have an even length");
        }
        int numSamples = pcm16Le.length / 2;
        int outLen = numSamples / 2;
        byte[] encoded = new byte[outLen];

        for (int i = 0, outIdx = 0; i < numSamples && outIdx < outLen; i += 2, outIdx++) {
            int byteIdx1 = i * 2;
            int byteIdx2 = (i + 1) * 2;
            short s1 = 0, s2 = 0;
            if (byteIdx1 + 1 < pcm16Le.length) {
                s1 = (short) ((pcm16Le[byteIdx1] & 0xFF) | (pcm16Le[byteIdx1 + 1] << 8));
            }
            if (byteIdx2 + 1 < pcm16Le.length) {
                s2 = (short) ((pcm16Le[byteIdx2] & 0xFF) | (pcm16Le[byteIdx2 + 1] << 8));
            }

            int d1 = s1 - sbi1;
            int d2 = s2 - sbi2;
            sbi1 = s1;
            sbi2 = s2;

            int code1 = (d1 >> 10) & 0x3F;
            int code2 = (d2 >> 14) & 0x03;
            int b = (code2 << 6) | code1;
            encoded[outIdx] = (byte) b;
        }
        return encoded;
    }

    @Override
    public byte[] decodeToPcm16Le(byte[] payload) {
        Objects.requireNonNull(payload, "payload");
        byte[] pcm = new byte[payload.length * 4];
        for (int i = 0, outIdx = 0; i < payload.length; i++, outIdx += 4) {
            int b = payload[i] & 0xFF;
            int code1 = b & 0x3F;
            int code2 = (b >> 6) & 0x03;

            int d1 = (code1 << 10);
            int d2 = (code2 << 14);

            int s1 = sbi1 + d1;
            int s2 = sbi2 + d2;
            sbi1 = s1;
            sbi2 = s2;

            pcm[outIdx] = (byte) (s1 & 0xFF);
            pcm[outIdx + 1] = (byte) ((s1 >> 8) & 0xFF);
            pcm[outIdx + 2] = (byte) (s2 & 0xFF);
            pcm[outIdx + 3] = (byte) ((s2 >> 8) & 0xFF);
        }
        return pcm;
    }
}
