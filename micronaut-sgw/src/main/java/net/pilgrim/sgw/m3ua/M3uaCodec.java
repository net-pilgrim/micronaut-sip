package net.pilgrim.sgw.m3ua;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * RFC 4666 M3UA Encoder and Decoder.
 */
public final class M3uaCodec {

    public static final int HEADER_LENGTH = 8;

    private M3uaCodec() {}

    /**
     * Encodes an M3uaMessage into wire bytes.
     */
    public static byte[] encode(M3uaMessage message) {
        if (message == null) {
            throw new IllegalArgumentException("M3uaMessage cannot be null");
        }

        ByteArrayOutputStream paramsOut = new ByteArrayOutputStream();
        for (M3uaParameter param : message.getParameters()) {
            int tag = param.getTag();
            byte[] val = param.getValue();
            int paramLen = 4 + val.length;

            paramsOut.write((tag >> 8) & 0xFF);
            paramsOut.write(tag & 0xFF);
            paramsOut.write((paramLen >> 8) & 0xFF);
            paramsOut.write(paramLen & 0xFF);
            paramsOut.writeBytes(val);

            // Pad to 4-byte boundary
            int rem = paramLen % 4;
            if (rem != 0) {
                int pad = 4 - rem;
                for (int i = 0; i < pad; i++) {
                    paramsOut.write(0);
                }
            }
        }

        byte[] paramBytes = paramsOut.toByteArray();
        int totalLength = HEADER_LENGTH + paramBytes.length;

        ByteArrayOutputStream msgOut = new ByteArrayOutputStream(totalLength);
        // Header
        msgOut.write(message.getVersion() & 0xFF);
        msgOut.write(message.getReserved() & 0xFF);
        msgOut.write(message.getMessageClass() & 0xFF);
        msgOut.write(message.getMessageType() & 0xFF);

        msgOut.write((totalLength >> 24) & 0xFF);
        msgOut.write((totalLength >> 16) & 0xFF);
        msgOut.write((totalLength >> 8) & 0xFF);
        msgOut.write(totalLength & 0xFF);

        msgOut.writeBytes(paramBytes);
        return msgOut.toByteArray();
    }

    /**
     * Decodes wire bytes into an M3uaMessage.
     */
    public static M3uaMessage decode(byte[] data) {
        if (data == null || data.length < HEADER_LENGTH) {
            throw new IllegalArgumentException("M3UA message too short: " + (data == null ? 0 : data.length));
        }

        int version = data[0] & 0xFF;
        int reserved = data[1] & 0xFF;
        int msgClass = data[2] & 0xFF;
        int msgType = data[3] & 0xFF;
        int length = ((data[4] & 0xFF) << 24) |
                ((data[5] & 0xFF) << 16) |
                ((data[6] & 0xFF) << 8) |
                (data[7] & 0xFF);

        if (length < HEADER_LENGTH || length > data.length) {
            throw new IllegalArgumentException("Invalid M3UA length in header (" + length + ") for buffer (" + data.length + ")");
        }

        M3uaMessage msg = new M3uaMessage(msgClass, msgType);
        msg.setVersion(version);
        msg.setReserved(reserved);

        int offset = HEADER_LENGTH;
        while (offset + 4 <= length) {
            int tag = ((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF);
            int paramLen = ((data[offset + 2] & 0xFF) << 8) | (data[offset + 3] & 0xFF);

            if (paramLen < 4 || offset + paramLen > length) {
                throw new IllegalArgumentException("Invalid M3UA parameter length " + paramLen + " at offset " + offset + " (message length " + length + ")");
            }

            int valLen = paramLen - 4;
            byte[] val = new byte[valLen];
            System.arraycopy(data, offset + 4, val, 0, valLen);
            msg.addParameter(new M3uaParameter(tag, val));

            // Align offset to 4-byte boundary
            int rem = paramLen % 4;
            int paddedLen = rem == 0 ? paramLen : paramLen + (4 - rem);
            offset += paddedLen;
        }

        return msg;
    }
}
