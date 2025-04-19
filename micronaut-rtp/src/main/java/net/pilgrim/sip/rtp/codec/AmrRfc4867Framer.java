package net.pilgrim.sip.rtp.codec;

import java.util.Objects;

/**
 * RFC 4867 octet-aligned single-frame packing/unpacking.
 */
final class AmrRfc4867Framer {

    private AmrRfc4867Framer() {}

    static byte[] packOctetAligned(byte[] amrStorageFrame) {
        Objects.requireNonNull(amrStorageFrame, "amrStorageFrame");
        if (amrStorageFrame.length == 0) {
            throw new IllegalArgumentException("AMR storage frame cannot be empty");
        }
        // Extract FT and Q from first byte of storage format:
        // Storage format header: | 3-bit padding (0) | 4-bit FT | 1-bit Q |
        byte firstByte = amrStorageFrame[0];
        int ft = (firstByte >> 1) & 0x0F;
        int q = firstByte & 0x01;

        // RFC 4867 octet-aligned payload:
        // Byte 0: CMR (Codec Mode Request) = 0xF0 (no mode request = 11110000)
        // Byte 1: ToC (Table of Contents) = F (0) | FT (4 bits) | Q (1 bit) | 2-bit padding (0)
        //          -> (ft << 3) | (q << 2)
        // Bytes 2..: speech payload (amrStorageFrame[1..])

        byte cmr = (byte) 0xF0;
        byte toc = (byte) ((ft << 3) | (q << 2));

        byte[] rtpPayload = new byte[1 + 1 + (amrStorageFrame.length - 1)];
        rtpPayload[0] = cmr;
        rtpPayload[1] = toc;
        System.arraycopy(amrStorageFrame, 1, rtpPayload, 2, amrStorageFrame.length - 1);
        return rtpPayload;
    }

    static byte[] unpackOctetAligned(byte[] rtpPayload) {
        Objects.requireNonNull(rtpPayload, "rtpPayload");
        if (rtpPayload.length < 2) {
            throw new IllegalArgumentException("RTP payload too short for RFC 4867 octet-aligned framing");
        }
        // rtpPayload[0] = CMR
        // rtpPayload[1] = ToC: F (bit 7), FT (bits 6-3), Q (bit 2), padding (bits 1-0)
        byte toc = rtpPayload[1];
        int ft = (toc >> 3) & 0x0F;
        int q = (toc >> 2) & 0x01;

        // Storage format header: | 3-bit padding (0) | 4-bit FT | 1-bit Q |
        byte storageHeader = (byte) ((ft << 1) | q);

        byte[] amrStorageFrame = new byte[1 + (rtpPayload.length - 2)];
        amrStorageFrame[0] = storageHeader;
        System.arraycopy(rtpPayload, 2, amrStorageFrame, 1, rtpPayload.length - 2);
        return amrStorageFrame;
    }
}
