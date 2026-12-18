package net.pilgrim.sgw.m3ua.sccp;

import java.io.ByteArrayOutputStream;

/**
 * ITU-T Q.713 SCCP UDT, XUDT, and LUDT Encoder and Decoder.
 */
public final class SccpCodec {

    private static final int DEFAULT_HOP_COUNTER = 15;

    private SccpCodec() {}

    /**
     * Encodes an SCCP message into wire bytes (UDT for payloads &lt;= 255 bytes, LUDT for larger payloads).
     */
    public static byte[] encode(SccpMessage message) {
        if (message == null) {
            throw new IllegalArgumentException("SccpMessage cannot be null");
        }

        byte[] calledBytes = encodeAddress(message.getCalledPc(), message.getCalledSsn());
        byte[] callingBytes = encodeAddress(message.getCallingPc(), message.getCallingSsn());
        byte[] data = message.getUserData();

        if (data.length > 255 || message.getMessageType() == SccpMessage.TYPE_LUDT) {
            return encodeLudt(message.getProtocolClass(), calledBytes, callingBytes, data);
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // 1. Message Type (UDT = 0x09)
        out.write(SccpMessage.TYPE_UDT);

        // 2. Protocol Class
        out.write(message.getProtocolClass() & 0xFF);

        // 3. Pointers to Called Party, Calling Party, Data (ITU-T Q.713 §4.9)
        int ptrCalled = 3;
        int ptrCalling = 2 + 1 + calledBytes.length;
        int ptrData = 1 + 1 + calledBytes.length + 1 + callingBytes.length;
        out.write(ptrCalled);
        out.write(ptrCalling);
        out.write(ptrData);

        // 4. Called Party Address
        out.write(calledBytes.length);
        out.writeBytes(calledBytes);

        // 5. Calling Party Address
        out.write(callingBytes.length);
        out.writeBytes(callingBytes);

        // 6. Data (1-byte length, <= 255)
        out.write(data.length);
        out.writeBytes(data);

        return out.toByteArray();
    }

    private static byte[] encodeLudt(int protocolClass, byte[] calledBytes, byte[] callingBytes, byte[] data) {
        if (data.length > 65535) {
            throw new IllegalArgumentException("SCCP LUDT user data exceeds 65535 bytes: " + data.length);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // ITU-T Q.713 §4.20: LUDT has 2-byte little-endian pointers and 2-byte little-endian data length
        out.write(SccpMessage.TYPE_LUDT);
        out.write(protocolClass & 0xFF);
        out.write(DEFAULT_HOP_COUNTER);

        // Pointers start at bytes 3..4 (called), 5..6 (calling), 7..8 (data), 9..10 (optional = 0)
        // Pointer value is relative to the first octet of the pointer field itself.
        int ptrCalled = 8; // 3 + 8 = 11
        int ptrCalling = 6 + 1 + calledBytes.length;
        int ptrData = 4 + 1 + calledBytes.length + 1 + callingBytes.length;
        writeUint16Le(out, ptrCalled);
        writeUint16Le(out, ptrCalling);
        writeUint16Le(out, ptrData);
        writeUint16Le(out, 0); // no optional parameters

        out.write(calledBytes.length);
        out.writeBytes(calledBytes);

        out.write(callingBytes.length);
        out.writeBytes(callingBytes);

        writeUint16Le(out, data.length);
        out.writeBytes(data);
        return out.toByteArray();
    }

    private static byte[] encodeAddress(int pc, int ssn) {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        // Bit 6 (0x40): Routing on SSN; Bit 1 (0x02): SSN present; Bit 0 (0x01): PC present
        int ai = 0x42 | (pc > 0 ? 0x01 : 0x00);
        buf.write(ai);
        if (pc > 0) {
            writeUint16Le(buf, pc & 0x3FFF);
        }
        buf.write(ssn & 0xFF);
        return buf.toByteArray();
    }

    /**
     * Decodes raw SCCP UDT, XUDT, or LUDT bytes into an SccpMessage.
     */
    public static SccpMessage decode(byte[] raw) {
        if (raw == null || raw.length < 7) {
            throw new IllegalArgumentException("SCCP data too short");
        }

        int msgType = raw[0] & 0xFF;
        if (msgType != SccpMessage.TYPE_UDT
                && msgType != SccpMessage.TYPE_XUDT
                && msgType != SccpMessage.TYPE_LUDT) {
            throw new IllegalArgumentException("Unsupported SCCP message type: 0x" + Integer.toHexString(msgType));
        }

        SccpMessage msg = new SccpMessage();
        msg.setMessageType(msgType);
        msg.setProtocolClass(raw[1] & 0xFF);

        int idxCalled;
        int idxCalling;
        int idxData;
        boolean twoByteDataLen = false;

        if (msgType == SccpMessage.TYPE_UDT) {
            idxCalled = 2 + (raw[2] & 0xFF);
            idxCalling = 3 + (raw[3] & 0xFF);
            idxData = 4 + (raw[4] & 0xFF);
        } else if (msgType == SccpMessage.TYPE_XUDT) {
            // ITU-T Q.713 §4.18: byte 2 is Hop Counter; pointers are at bytes 3, 4, 5, (6 optional)
            if (raw.length < 9) {
                throw new IllegalArgumentException("SCCP XUDT data too short");
            }
            idxCalled = 3 + (raw[3] & 0xFF);
            idxCalling = 4 + (raw[4] & 0xFF);
            idxData = 5 + (raw[5] & 0xFF);
        } else {
            // ITU-T Q.713 §4.20: LUDT has Hop Counter at byte 2 and 2-byte LE pointers at 3, 5, 7, 9
            if (raw.length < 13) {
                throw new IllegalArgumentException("SCCP LUDT data too short");
            }
            idxCalled = 3 + readUint16Le(raw, 3);
            idxCalling = 5 + readUint16Le(raw, 5);
            idxData = 7 + readUint16Le(raw, 7);
            twoByteDataLen = true;
        }

        decodePartyAddress(raw, idxCalled, true, msg);
        decodePartyAddress(raw, idxCalling, false, msg);

        if (twoByteDataLen) {
            if (idxData + 2 > raw.length) {
                throw new IllegalArgumentException("SCCP LUDT data pointer out of bounds");
            }
            int dataLen = readUint16Le(raw, idxData);
            if (idxData + 2 + dataLen > raw.length) {
                throw new IllegalArgumentException("SCCP LUDT data length exceeds buffer");
            }
            byte[] data = new byte[dataLen];
            System.arraycopy(raw, idxData + 2, data, 0, dataLen);
            msg.setUserData(data);
        } else {
            if (idxData >= raw.length) {
                throw new IllegalArgumentException("SCCP data pointer out of bounds");
            }
            int dataLen = raw[idxData] & 0xFF;
            if (idxData + 1 + dataLen > raw.length) {
                throw new IllegalArgumentException("SCCP data length exceeds buffer");
            }
            byte[] data = new byte[dataLen];
            System.arraycopy(raw, idxData + 1, data, 0, dataLen);
            msg.setUserData(data);
        }

        return msg;
    }

    private static void decodePartyAddress(byte[] raw, int idx, boolean called, SccpMessage msg) {
        if (idx >= raw.length) {
            return;
        }
        int addrLen = raw[idx] & 0xFF;
        if (addrLen < 1 || idx + 1 + addrLen > raw.length) {
            return;
        }
        int ai = raw[idx + 1] & 0xFF;
        boolean hasPc = (ai & 0x01) != 0;
        boolean hasSsn = (ai & 0x02) != 0;
        int cursor = idx + 2;
        int end = idx + 1 + addrLen;

        if (hasPc && cursor + 2 <= end) {
            int pc = readUint16Le(raw, cursor) & 0x3FFF;
            if (called) {
                msg.setCalledPc(pc);
            } else {
                msg.setCallingPc(pc);
            }
            cursor += 2;
        }
        if (hasSsn && cursor < end) {
            int ssn = raw[cursor] & 0xFF;
            if (called) {
                msg.setCalledSsn(ssn);
            } else {
                msg.setCallingSsn(ssn);
            }
        }
    }

    private static void writeUint16Le(ByteArrayOutputStream out, int value) {
        out.write(value & 0xFF);
        out.write((value >>> 8) & 0xFF);
    }

    private static int readUint16Le(byte[] raw, int offset) {
        return (raw[offset] & 0xFF) | ((raw[offset + 1] & 0xFF) << 8);
    }
}
