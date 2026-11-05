package net.pilgrim.sgw.m3ua;

import net.pilgrim.sgw.m3ua.sccp.SccpCodec;
import net.pilgrim.sgw.m3ua.sccp.SccpMessage;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class M3uaCodecTest {

    @Test
    void testEncodeDecodeAspUp() {
        M3uaMessage aspUp = M3uaMessage.aspUp();
        byte[] bytes = M3uaCodec.encode(aspUp);

        assertNotNull(bytes);
        assertEquals(8, bytes.length, "ASPUP without params should be exactly 8 bytes (header only)");
        assertEquals(1, bytes[0], "Version 1");
        assertEquals(M3uaMessage.CLASS_ASPSM, bytes[2], "Class ASPSM");
        assertEquals(M3uaMessage.TYPE_ASPUP, bytes[3], "Type ASPUP");

        M3uaMessage decoded = M3uaCodec.decode(bytes);
        assertNotNull(decoded);
        assertEquals(M3uaMessage.CLASS_ASPSM, decoded.getMessageClass());
        assertEquals(M3uaMessage.TYPE_ASPUP, decoded.getMessageType());
    }

    @Test
    void testEncodeDecodeAspActive() {
        M3uaMessage aspActive = M3uaMessage.aspActive(1); // Traffic Mode: Override
        byte[] bytes = M3uaCodec.encode(aspActive);

        assertNotNull(bytes);
        assertTrue(bytes.length >= 16);

        M3uaMessage decoded = M3uaCodec.decode(bytes);
        assertEquals(M3uaMessage.CLASS_ASPTM, decoded.getMessageClass());
        assertEquals(M3uaMessage.TYPE_ASPAC, decoded.getMessageType());

        assertTrue(decoded.findParameter(M3uaParameter.TAG_TRAFFIC_MODE_TYPE).isPresent());
        assertEquals(1, decoded.findParameter(M3uaParameter.TAG_TRAFFIC_MODE_TYPE).get().asInt());
    }

    @Test
    void testEncodeDecodeDataWithSccpPayload() {
        byte[] tcapDummy = new byte[]{0x62, 0x05, 0x48, 0x01, 0x01, 0x6C, 0x00};
        SccpMessage sccp = SccpMessage.udt(147, 146, tcapDummy);
        byte[] sccpBytes = SccpCodec.encode(sccp);

        assertNotNull(sccpBytes);
        SccpMessage decodedSccp = SccpCodec.decode(sccpBytes);
        assertEquals(146, decodedSccp.getCalledSsn());
        assertEquals(147, decodedSccp.getCallingSsn());
        assertArrayEquals(tcapDummy, decodedSccp.getUserData());

        // Wrap in M3UA DATA
        M3uaMessage m3uaData = M3uaMessage.data(1001, 2002, 3, 2, 0, 0, sccpBytes);
        byte[] m3uaBytes = M3uaCodec.encode(m3uaData);

        assertNotNull(m3uaBytes);
        M3uaMessage decodedM3ua = M3uaCodec.decode(m3uaBytes);
        assertEquals(M3uaMessage.CLASS_TRANSFER, decodedM3ua.getMessageClass());
        assertEquals(M3uaMessage.TYPE_DATA, decodedM3ua.getMessageType());

        assertTrue(decodedM3ua.findParameter(M3uaParameter.TAG_PROTOCOL_DATA).isPresent());
        byte[] protoData = decodedM3ua.findParameter(M3uaParameter.TAG_PROTOCOL_DATA).get().getValue();
        assertTrue(protoData.length > 12);

        // Extract SCCP bytes from protocol data (offset 12)
        byte[] extractedSccp = new byte[protoData.length - 12];
        System.arraycopy(protoData, 12, extractedSccp, 0, extractedSccp.length);

        SccpMessage finalSccp = SccpCodec.decode(extractedSccp);
        assertEquals(146, finalSccp.getCalledSsn());
        assertEquals(147, finalSccp.getCallingSsn());
        assertArrayEquals(tcapDummy, finalSccp.getUserData());
    }
}
