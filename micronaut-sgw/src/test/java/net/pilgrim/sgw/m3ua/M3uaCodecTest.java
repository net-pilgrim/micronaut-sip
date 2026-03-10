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

    @Test
    void testSccpLargePayloadUsesLudtWithoutTruncationAndParsesPcAndXudt() {
        // Payload > 255 bytes must encode as LUDT without silent 1-byte length truncation
        byte[] largePayload = new byte[400];
        for (int i = 0; i < largePayload.length; i++) {
            largePayload[i] = (byte) (i & 0xFF);
        }
        SccpMessage msg = SccpMessage.udt(147, 146, largePayload);
        msg.setCalledPc(2002);
        msg.setCallingPc(1001);

        byte[] encoded = SccpCodec.encode(msg);
        assertEquals(SccpMessage.TYPE_LUDT, encoded[0] & 0xFF);

        SccpMessage decoded = SccpCodec.decode(encoded);
        assertEquals(SccpMessage.TYPE_LUDT, decoded.getMessageType());
        assertEquals(146, decoded.getCalledSsn());
        assertEquals(147, decoded.getCallingSsn());
        assertEquals(2002, decoded.getCalledPc());
        assertEquals(1001, decoded.getCallingPc());
        assertArrayEquals(largePayload, decoded.getUserData());

        // Hand-crafted ITU-T Q.713 XUDT (type=0x11, class=0x00, hopCounter=15, ptrs at 3,4,5,6; PC+SSN AI=0x43)
        byte[] xudt = new byte[]{
                0x11, 0x00, 0x0F,           // type=XUDT, class=0, hopCounter=15
                0x04, 0x08, 0x0C, 0x00,     // ptrCalled=4 (->idx 7), ptrCalling=8 (->idx 12), ptrData=12 (->idx 17), ptrOpt=0
                0x04, 0x43, (byte) 0xD2, 0x07, (byte) 146, // called: len=4, AI=0x43 (PC+SSN), PC=2002 LE, SSN=146
                0x04, 0x43, (byte) 0xE9, 0x03, (byte) 147, // calling: len=4, AI=0x43, PC=1001 LE, SSN=147
                0x03, 0x62, 0x01, 0x00                     // data: len=3, payload=62 01 00
        };
        SccpMessage decodedXudt = SccpCodec.decode(xudt);
        assertEquals(SccpMessage.TYPE_XUDT, decodedXudt.getMessageType());
        assertEquals(2002, decodedXudt.getCalledPc());
        assertEquals(146, decodedXudt.getCalledSsn());
        assertEquals(1001, decodedXudt.getCallingPc());
        assertEquals(147, decodedXudt.getCallingSsn());
        assertArrayEquals(new byte[]{0x62, 0x01, 0x00}, decodedXudt.getUserData());

        // M3UA rejects parameter whose declared length exceeds the M3UA message length
        byte[] badParam = new byte[]{1, 0, 3, 1, 0, 0, 0, 16, 0x00, 0x0B, 0x00, 0x20, 0, 0, 0, 0};
        assertThrows(IllegalArgumentException.class, () -> M3uaCodec.decode(badParam));
    }
}
