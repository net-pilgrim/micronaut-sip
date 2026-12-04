package net.pilgrim.sgw.serialization;

import net.pilgrim.sgw.asn1.inap.InapCamelCodec;
import net.pilgrim.sgw.config.SignallingGatewayConfiguration;
import net.pilgrim.sgw.model.TcapComponent;
import net.pilgrim.sgw.model.TcapMessage;
import net.pilgrim.sgw.model.TcapMessageType;
import net.pilgrim.sip.model.SipHeaders;
import net.pilgrim.sip.model.SipMethod;
import net.pilgrim.sip.model.SipRequest;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TcapSerializerTest {

    private final TcapSerializerRegistry registry = new TcapSerializerRegistry();

    private TcapMessage sampleInitialDp() {
        TcapComponent idp = TcapComponent.invoke(1, "initialDP", Map.of(
                "serviceKey", 42,
                "calledPartyNumber", "33612345678",
                "callingPartyNumber", "33698765432"
        ));
        // Deliberately also attach berHex to verify FullJson strips it
        idp.setBerHex(InapCamelCodec.encodeInitialDP(42, "33612345678", "33698765432").toHex());
        return TcapMessage.begin("a1b2c3d4", "cap-gsmSSF-to-gsmSCF-AC", List.of(idp));
    }

    @Test
    void testFullJsonStripsBinaryFieldsAndRoundTrips() {
        TcapSerializer serializer = registry.get(TcapSerializationFormat.FULL_JSON);
        byte[] wire = serializer.encode(sampleInitialDp());
        String json = new String(wire, StandardCharsets.UTF_8);

        assertEquals("application/json", serializer.contentType());
        assertTrue(json.startsWith("{"));
        assertTrue(json.contains("\"parameters\""));
        assertFalse(json.contains("\"berHex\""), "FULL_JSON must not emit berHex");
        assertFalse(json.contains("\"berBase64\""), "FULL_JSON must not emit berBase64");

        TcapMessage decoded = serializer.decode(wire);
        assertEquals(TcapMessageType.TC_BEGIN, decoded.getType());
        assertEquals("a1b2c3d4", decoded.getOtid());
        assertEquals(1, decoded.getComponents().size());
        assertEquals("initialDP", decoded.getComponents().get(0).getOperation());
        assertEquals(42, ((Number) decoded.getComponents().get(0).getParameters().get("serviceKey")).intValue());
    }

    @Test
    void testJsonBinaryInapEmitsJsonEnvelopeWithBase64BerPayloadAndDecodesParameters() {
        TcapSerializer serializer = registry.get(TcapSerializationFormat.JSON_BINARY_INAP);
        TcapMessage msg = TcapMessage.begin("a1b2c3d4", "cap-gsmSSF-to-gsmSCF-AC", List.of(
                TcapComponent.invoke(1, "initialDP", Map.of(
                        "serviceKey", 42,
                        "calledPartyNumber", "33612345678",
                        "callingPartyNumber", "33698765432"
                ))
        ));

        byte[] wire = serializer.encode(msg);
        String json = new String(wire, StandardCharsets.UTF_8);

        assertEquals("application/tcap+json;payload=ber", serializer.contentType());
        assertTrue(json.startsWith("{"));
        assertTrue(json.contains("\"berBase64\""), "JSON_BINARY_INAP must encode INAP payload as berBase64");
        assertFalse(json.contains("\"parameters\""), "JSON_BINARY_INAP must not emit text parameters map");
        assertFalse(json.contains("\"berHex\""));

        TcapMessage decoded = serializer.decode(wire);
        assertEquals(TcapMessageType.TC_BEGIN, decoded.getType());
        assertEquals("a1b2c3d4", decoded.getOtid());
        TcapComponent comp = decoded.getComponents().get(0);
        assertEquals("initialDP", comp.getOperation());
        assertNotNull(comp.getBerBase64());
        assertEquals(42, ((Number) comp.getParameters().get("serviceKey")).intValue());
        assertEquals("33612345678", comp.getParameters().get("calledPartyNumber"));
        assertEquals("33698765432", comp.getParameters().get("callingPartyNumber"));
    }

    @Test
    void testFullBinaryEmitsAsn1BerAndRoundTripsSemantically() {
        TcapSerializer serializer = registry.get(TcapSerializationFormat.FULL_BINARY);
        byte[] wire = serializer.encode(sampleInitialDp());

        assertEquals("application/vnd.3gpp.tcap", serializer.contentType());
        assertEquals(0x62, wire[0] & 0xFF, "TC_BEGIN must start with ITU-T Q.773 APPLICATION 2 tag (0x62)");

        TcapMessage decoded = serializer.decode(wire);
        assertEquals(TcapMessageType.TC_BEGIN, decoded.getType());
        assertEquals("a1b2c3d4", decoded.getOtid());
        assertEquals("cap-gsmSSF-to-gsmSCF-AC", decoded.getDialogue().getApplicationContext());
        TcapComponent comp = decoded.getComponents().get(0);
        assertEquals("initialDP", comp.getOperation());
        assertEquals(42, ((Number) comp.getParameters().get("serviceKey")).intValue());
        assertEquals("33612345678", comp.getParameters().get("calledPartyNumber"));
    }

    @Test
    void testRegistryContentNegotiationAndByteSniffing() {
        byte[] berBytes = registry.get(TcapSerializationFormat.FULL_BINARY).encode(sampleInitialDp());
        SipRequest berReqNoHeader = SipRequest.builder(SipMethod.INVITE, "sip:sgw@127.0.0.1:5060")
                .from("<sip:a@127.0.0.1>;tag=1").to("<sip:sgw@127.0.0.1>").callId("c1")
                .body(berBytes)
                .build();
        assertEquals(TcapSerializationFormat.FULL_BINARY, registry.resolveForRequest(berReqNoHeader).format());

        SipRequest hybridReq = SipRequest.builder(SipMethod.INVITE, "sip:sgw@127.0.0.1:5060")
                .from("<sip:a@127.0.0.1>;tag=1").to("<sip:sgw@127.0.0.1>").callId("c2")
                .contentType("application/tcap+json; payload=ber")
                .header(SipHeaders.ACCEPT, "application/vnd.3gpp.tcap")
                .body("{}")
                .build();
        assertEquals(TcapSerializationFormat.JSON_BINARY_INAP, registry.resolveForRequest(hybridReq).format());
        assertEquals(TcapSerializationFormat.FULL_BINARY, registry.resolveForResponse(hybridReq).format());

        SignallingGatewayConfiguration cfg = new SignallingGatewayConfiguration();
        cfg.setSerializationFormat(TcapSerializationFormat.FULL_BINARY);
        TcapSerializerRegistry customReg = new TcapSerializerRegistry(null, cfg);
        assertEquals(TcapSerializationFormat.FULL_BINARY, customReg.getDefault().format());
    }
}
