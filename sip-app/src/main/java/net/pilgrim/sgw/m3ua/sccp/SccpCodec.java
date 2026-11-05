package net.pilgrim.sgw.m3ua.sccp;

import java.io.ByteArrayOutputStream;

/**
 * ITU-T Q.713 SCCP UDT Encoder and Decoder.
 */
public final class SccpCodec {

    private SccpCodec() {}

    /**
     * Encodes an SCCP UDT message into wire bytes.
     */
    public static byte[] encode(SccpMessage message) {
        if (message == null) {
            throw new IllegalArgumentException("SccpMessage cannot be null");
        }

        ByteArrayOutputStream calledParty = new ByteArrayOutputStream();
        // Address Indicator: Routing on SSN (bit 6=1), SSN present (bit 1=1) -> 0x42
        calledParty.write(0x42);
        calledParty.write(message.getCalledSsn() & 0xFF);
        byte[] calledBytes = calledParty.toByteArray();

        ByteArrayOutputStream callingParty = new ByteArrayOutputStream();
        callingParty.write(0x42);
        callingParty.write(message.getCallingSsn() & 0xFF);
        byte[] callingBytes = callingParty.toByteArray();

        byte[] data = message.getUserData();

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // 1. Message Type (UDT = 0x09)
        out.write(SccpMessage.TYPE_UDT);

        // 2. Protocol Class (0x00)
        out.write(message.getProtocolClass() & 0xFF);

        // 3. Pointers to Called Party, Calling Party, Data
        // Offset 1: pointer to Called Party Address (from pointer byte 1)
        int ptrCalled = 3;
        out.write(ptrCalled);

        // Offset 2: pointer to Calling Party Address (from pointer byte 2)
        int ptrCalling = 2 + 1 + calledBytes.length;
        out.write(ptrCalling);

        // Offset 3: pointer to Data (from pointer byte 3)
        int ptrData = 1 + 1 + calledBytes.length + 1 + callingBytes.length;
        out.write(ptrData);

        // 4. Called Party Address
        out.write(calledBytes.length);
        out.writeBytes(calledBytes);

        // 5. Calling Party Address
        out.write(callingBytes.length);
        out.writeBytes(callingBytes);

        // 6. Data
        out.write(data.length);
        out.writeBytes(data);

        return out.toByteArray();
    }

    /**
     * Decodes raw SCCP bytes into an SccpMessage.
     */
    public static SccpMessage decode(byte[] raw) {
        if (raw == null || raw.length < 7) {
            throw new IllegalArgumentException("SCCP data too short");
        }

        int msgType = raw[0] & 0xFF;
        if (msgType != SccpMessage.TYPE_UDT && msgType != SccpMessage.TYPE_XUDT) {
            throw new IllegalArgumentException("Unsupported SCCP message type: 0x" + Integer.toHexString(msgType));
        }

        SccpMessage msg = new SccpMessage();
        msg.setMessageType(msgType);
        msg.setProtocolClass(raw[1] & 0xFF);

        int ptrCalled = raw[2] & 0xFF;
        int ptrCalling = raw[3] & 0xFF;
        int ptrData = raw[4] & 0xFF;

        int idxCalled = 2 + ptrCalled;
        if (idxCalled < raw.length) {
            int calledLen = raw[idxCalled] & 0xFF;
            if (idxCalled + 1 + calledLen <= raw.length && calledLen >= 2) {
                // Address indicator at idxCalled + 1, SSN at idxCalled + 2
                msg.setCalledSsn(raw[idxCalled + 2] & 0xFF);
            }
        }

        int idxCalling = 3 + ptrCalling;
        if (idxCalling < raw.length) {
            int callingLen = raw[idxCalling] & 0xFF;
            if (idxCalling + 1 + callingLen <= raw.length && callingLen >= 2) {
                msg.setCallingSsn(raw[idxCalling + 2] & 0xFF);
            }
        }

        int idxData = 4 + ptrData;
        if (idxData < raw.length) {
            int dataLen = raw[idxData] & 0xFF;
            if (idxData + 1 + dataLen <= raw.length) {
                byte[] data = new byte[dataLen];
                System.arraycopy(raw, idxData + 1, data, 0, dataLen);
                msg.setUserData(data);
            }
        }

        return msg;
    }
}
