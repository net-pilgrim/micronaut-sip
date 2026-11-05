package net.pilgrim.sgw.asn1.tcap;

import net.pilgrim.sgw.asn1.inap.InapCamelCodec;
import net.pilgrim.sgw.model.*;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TcapBerCodecTest {

    @Test
    void testEncodeDecodeTcBeginWithInitialDp() {
        TcapComponent idpComp = TcapComponent.invoke(1, "initialDP", Map.of(
                "serviceKey", 1,
                "calledPartyNumber", "33612345678",
                "callingPartyNumber", "33698765432"
        ));

        TcapMessage begin = TcapMessage.begin("01020304", "cap-gsmSSF-to-gsmSCF-AC", List.of(idpComp));

        byte[] encoded = TcapBerCodec.encode(begin);
        assertNotNull(encoded);
        assertTrue(encoded.length > 10);
        assertEquals((byte) 0x62, encoded[0], "First byte must be TCAP BEGIN tag 0x62");

        TcapMessage decoded = TcapBerCodec.decode(encoded);
        assertNotNull(decoded);
        assertEquals(TcapMessageType.TC_BEGIN, decoded.getType());
        assertEquals("01020304", decoded.getOtid());
        assertNotNull(decoded.getDialogue());
        assertEquals("cap-gsmSSF-to-gsmSCF-AC", decoded.getDialogue().getApplicationContext());
        assertEquals(1, decoded.getComponents().size());

        TcapComponent decodedComp = decoded.getComponents().get(0);
        assertEquals(1, decodedComp.getInvokeId());
        assertEquals("initialDP", decodedComp.getOperation());
        assertNotNull(decodedComp.getBerHex());
    }

    @Test
    void testEncodeDecodeTcContinueWithConnect() {
        TcapComponent connectComp = TcapComponent.invoke(2, "connect", Map.of(
                "destinationRoutingAddress", "33699887766"
        ));

        TcapMessage cont = TcapMessage.continueDialogue("01020304", "05060708", List.of(connectComp));

        byte[] encoded = TcapBerCodec.encode(cont);
        assertNotNull(encoded);
        assertEquals((byte) 0x65, encoded[0], "First byte must be TCAP CONTINUE tag 0x65");

        TcapMessage decoded = TcapBerCodec.decode(encoded);
        assertNotNull(decoded);
        assertEquals(TcapMessageType.TC_CONTINUE, decoded.getType());
        assertEquals("01020304", decoded.getOtid());
        assertEquals("05060708", decoded.getDtid());
        assertEquals(1, decoded.getComponents().size());
        assertEquals("connect", decoded.getComponents().get(0).getOperation());
    }

    @Test
    void testEncodeDecodeTcEnd() {
        TcapMessage end = TcapMessage.end("05060708", List.of());

        byte[] encoded = TcapBerCodec.encode(end);
        assertEquals((byte) 0x64, encoded[0], "First byte must be TCAP END tag 0x64");

        TcapMessage decoded = TcapBerCodec.decode(encoded);
        assertEquals(TcapMessageType.TC_END, decoded.getType());
        assertEquals("05060708", decoded.getDtid());
    }
}
