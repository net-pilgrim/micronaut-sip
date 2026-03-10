package net.pilgrim.sgw;

import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import jakarta.inject.Inject;
import net.pilgrim.sgw.model.TcapComponent;
import net.pilgrim.sgw.model.TcapMessage;
import net.pilgrim.sgw.model.TcapMessageType;
import net.pilgrim.sgw.serialization.TcapSerializationFormat;
import net.pilgrim.sgw.serialization.TcapSerializer;
import net.pilgrim.sgw.serialization.TcapSerializerRegistry;
import net.pilgrim.sip.client.ReactiveSipClient;
import net.pilgrim.sip.model.SipHeaders;
import net.pilgrim.sip.model.SipMethod;
import net.pilgrim.sip.model.SipRequest;
import net.pilgrim.sip.model.SipResponse;
import net.pilgrim.sip.transport.SipNettyServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@MicronautTest(environments = "test")
class SignallingGatewaySerializationIntegrationTest {

    @Inject
    SipNettyServer server;

    @Inject
    ReactiveSipClient client;

    @Inject
    TcapSerializerRegistry serializerRegistry;

    @Test
    void testSgwDialogueRoundTripInEverySerializationFormat() {
        for (TcapSerializationFormat format : TcapSerializationFormat.values()) {
            verifyRoundTrip(format);
        }
    }

    private void verifyRoundTrip(TcapSerializationFormat format) {
        InetSocketAddress dest = new InetSocketAddress("127.0.0.1", server.getPort());
        TcapSerializer serializer = serializerRegistry.get(format);
        String callId = "sgw-fmt-" + format.name().toLowerCase() + "-" + UUID.randomUUID();

        TcapMessage begin = TcapMessage.begin("0a0b0c0d", "cap-gsmSSF-to-gsmSCF-AC", List.of(
                TcapComponent.invoke(1, "initialDP", Map.of(
                        "serviceKey", 10,
                        "calledPartyNumber", "33611112222",
                        "callingPartyNumber", "33633334444"
                ))
        ));
        byte[] payload = serializer.encode(begin);

        SipRequest invite = SipRequest.builder(SipMethod.INVITE, "sip:sgw@127.0.0.1:" + server.getPort())
                .from("<sip:ssf@127.0.0.1>;tag=tag-" + format.name())
                .to("<sip:sgw@127.0.0.1>")
                .callId(callId)
                .contentType(serializer.contentType())
                .body(payload)
                .build();

        SipResponse ok = client.send(invite, dest).block(Duration.ofSeconds(3));
        assertNotNull(ok);
        assertEquals(200, ok.getStatusCode());
        assertTrue(serializer.supportsContentType(ok.getContentType()),
                "Expected response Content-Type for " + format + ", got " + ok.getContentType());

        byte[] respBytes = ok.getBody();
        assertNotNull(respBytes);
        assertTrue(respBytes.length > 0);

        if (format == TcapSerializationFormat.FULL_BINARY) {
            assertEquals(0x65, respBytes[0] & 0xFF, "Expected TC_CONTINUE BER tag 0x65");
        } else if (format == TcapSerializationFormat.JSON_BINARY_INAP) {
            String respJson = new String(respBytes, StandardCharsets.UTF_8);
            assertTrue(respJson.startsWith("{"));
            assertFalse(respJson.contains("\"parameters\""));
        } else {
            String respJson = new String(respBytes, StandardCharsets.UTF_8);
            assertTrue(respJson.startsWith("{"));
            assertFalse(respJson.contains("\"berBase64\""));
            assertFalse(respJson.contains("\"berHex\""));
        }

        TcapMessage continueMsg = serializer.decode(respBytes);
        assertEquals(TcapMessageType.TC_CONTINUE, continueMsg.getType());
        assertFalse(continueMsg.getComponents().isEmpty());

        client.sendAck(invite, ok, dest).block(Duration.ofSeconds(2));

        // Mid-dialog INFO (TC_CONTINUE) must match the server's 4-byte hex DTID cleanly in ALL formats (including FULL_BINARY)
        TcapMessage midContinue = TcapMessage.continueDialogue("0a0b0c0d", continueMsg.getOtid(), List.of(
                TcapComponent.invoke(2, "playAndCollectUserInfo", Map.of("messageId", 1, "minDigits", 1, "maxDigits", 4))
        ));
        SipRequest infoReq = SipRequest.builder(SipMethod.INFO, "sip:sgw@127.0.0.1:" + server.getPort())
                .from(invite.getFrom())
                .to(ok.getTo())
                .callId(callId)
                .cseq(2, SipMethod.INFO)
                .contentType(serializer.contentType())
                .body(serializer.encode(midContinue))
                .build();
        SipResponse infoOk = client.send(infoReq, dest).block(Duration.ofSeconds(3));
        assertNotNull(infoOk);
        assertEquals(200, infoOk.getStatusCode());
        assertNull(infoOk.getHeaders().get("X-TCAP-Error"), "Mid-dialog TC_CONTINUE must not abort with unrecognizedTxId in " + format);
        TcapMessage infoRespTcap = serializer.decode(infoOk.getBody());
        assertEquals(TcapMessageType.TC_CONTINUE, infoRespTcap.getType());

        SipResponse byeOk = client.sendBye(invite, ok, dest).block(Duration.ofSeconds(3));
        assertNotNull(byeOk);
        assertEquals(200, byeOk.getStatusCode());
    }

    @Test
    void testCrossFormatNegotiationBinaryRequestWithHybridAcceptHeader() {
        InetSocketAddress dest = new InetSocketAddress("127.0.0.1", server.getPort());
        TcapSerializer binary = serializerRegistry.get(TcapSerializationFormat.FULL_BINARY);
        TcapSerializer hybrid = serializerRegistry.get(TcapSerializationFormat.JSON_BINARY_INAP);

        TcapMessage begin = TcapMessage.begin("11223344", "cap-gsmSSF-to-gsmSCF-AC", List.of(
                TcapComponent.invoke(1, "initialDP", Map.of(
                        "serviceKey", 1,
                        "calledPartyNumber", "33600001111",
                        "callingPartyNumber", "33600002222"
                ))
        ));

        SipRequest invite = SipRequest.builder(SipMethod.INVITE, "sip:sgw@127.0.0.1:" + server.getPort())
                .from("<sip:ssf@127.0.0.1>;tag=cross-fmt")
                .to("<sip:sgw@127.0.0.1>")
                .callId("sgw-cross-fmt-" + UUID.randomUUID())
                .contentType(binary.contentType())
                .header(SipHeaders.ACCEPT, hybrid.contentType())
                .body(binary.encode(begin))
                .build();

        SipResponse ok = client.send(invite, dest).block(Duration.ofSeconds(3));
        assertNotNull(ok);
        assertEquals(200, ok.getStatusCode());
        assertEquals(hybrid.contentType(), ok.getContentType());

        TcapMessage decoded = hybrid.decode(ok.getBody());
        assertEquals(TcapMessageType.TC_CONTINUE, decoded.getType());
        client.sendBye(invite, ok, dest).block(Duration.ofSeconds(3));
    }
}
