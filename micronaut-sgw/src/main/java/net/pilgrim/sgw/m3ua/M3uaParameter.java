package net.pilgrim.sgw.m3ua;

import java.util.Arrays;
import java.util.Objects;

/**
 * RFC 4666 M3UA Parameter (TLV with 4-byte boundary padding).
 */
public class M3uaParameter {

    public static final int TAG_NETWORK_APPEARANCE = 0x0200;
    public static final int TAG_PROTOCOL_DATA = 0x0210;
    public static final int TAG_ROUTING_CONTEXT = 0x0006;
    public static final int TAG_DIAGNOSTIC_INFO = 0x0007;
    public static final int TAG_HEARTBEAT_DATA = 0x0009;
    public static final int TAG_ERROR_CODE = 0x000C;
    public static final int TAG_STATUS = 0x000D;
    public static final int TAG_TRAFFIC_MODE_TYPE = 0x0011;
    public static final int TAG_CORRELATION_ID = 0x0013;
    public static final int TAG_ASP_IDENTIFIER = 0x0212;

    private final int tag;
    private final byte[] value;

    public M3uaParameter(int tag, byte[] value) {
        this.tag = tag;
        this.value = value != null ? value : new byte[0];
    }

    public int getTag() {
        return tag;
    }

    public byte[] getValue() {
        return value;
    }

    public int getLength() {
        return 4 + value.length; // Tag (2) + Length (2) + Value
    }

    public int getPaddedLength() {
        int len = getLength();
        int rem = len % 4;
        return rem == 0 ? len : len + (4 - rem);
    }

    public static M3uaParameter ofInt(int tag, int value) {
        byte[] bytes = new byte[]{
                (byte) ((value >> 24) & 0xFF),
                (byte) ((value >> 16) & 0xFF),
                (byte) ((value >> 8) & 0xFF),
                (byte) (value & 0xFF)
        };
        return new M3uaParameter(tag, bytes);
    }

    public int asInt() {
        if (value.length < 4) return 0;
        return ((value[0] & 0xFF) << 24) |
                ((value[1] & 0xFF) << 16) |
                ((value[2] & 0xFF) << 8) |
                (value[3] & 0xFF);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof M3uaParameter that)) return false;
        return tag == that.tag && Arrays.equals(value, that.value);
    }

    @Override
    public int hashCode() {
        return Objects.hash(tag, Arrays.hashCode(value));
    }
}
