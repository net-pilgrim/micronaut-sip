package net.pilgrim.sgw;

import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import jakarta.inject.Inject;
import net.pilgrim.sip.client.ReactiveSipClient;
import net.pilgrim.sip.model.SipMethod;
import net.pilgrim.sip.model.SipRequest;
import net.pilgrim.sip.model.SipResponse;
import net.pilgrim.sip.router.SipDispatcher;
import net.pilgrim.sip.transport.SipNettyServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@MicronautTest
class SignallingGatewayScpCallIntegrationTest {

    @Inject
    SipNettyServer server;

    @Inject
    ReactiveSipClient client;

    @Inject
    SipDispatcher dispatcher;

    @BeforeEach
    @AfterEach
    void cleanup() {
        dispatcher.clearTimerCaches();
    }

    @Test
    void testScpDrivenCallWithPlayAnnouncement() {
        InetSocketAddress serverAddress = new InetSocketAddress("127.0.0.1", server.getPort());
        String callId = "scp-voice-" + UUID.randomUUID();

        // Standard SDP offer from caller
        String sdpOffer = "v=0\r\n" +
                "o=caller 1000 1000 IN IP4 127.0.0.1\r\n" +
                "s=-\r\n" +
                "c=IN IP4 127.0.0.1\r\n" +
                "t=0 0\r\n" +
                "m=audio 40002 RTP/AVP 0 101\r\n" +
                "a=rtpmap:0 PCMU/8000\r\n";

        // 1. Inbound Call to SCP Service endpoint: sip:scp-call@...
        SipRequest invite = SipRequest.builder(SipMethod.INVITE, "sip:scp-call@127.0.0.1:" + server.getPort())
                .from("<sip:caller@127.0.0.1>;tag=caller-tag")
                .to("<sip:scp-call@127.0.0.1>")
                .callId(callId)
                .contentType("application/sdp")
                .body(sdpOffer)
                .build();

        SipResponse response = client.send(invite, serverAddress).block(Duration.ofSeconds(4));
        assertNotNull(response);

        // 2. Gateway triggers SCP, receives PlayAnnouncement (PA), and redirects caller to NetAnn
        assertEquals(302, response.getStatusCode(), "Expected 302 Moved Temporarily redirecting to NetAnn");
        assertEquals("PlayAnnouncement", response.getHeaders().get("X-SCP-Action"));

        String contact = response.getHeaders().getContact();
        assertNotNull(contact);
        assertTrue(contact.contains("sip:annc@"), "Contact should point to NetAnn announcement service");
        assertTrue(contact.contains("play="), "Contact should specify prompt to play");

        // Extract redirect URI from Contact header (e.g. <sip:annc@127.0.0.1:port;play=...>)
        String redirectUri = contact.replace("<", "").replace(">", "");

        // 3. Caller follows redirect to Announcement service
        String anncCallId = "annc-" + UUID.randomUUID();
        SipRequest anncInvite = SipRequest.builder(SipMethod.INVITE, redirectUri)
                .from("<sip:caller@127.0.0.1>;tag=caller-tag-2")
                .to("<" + redirectUri + ">")
                .callId(anncCallId)
                .contentType("application/sdp")
                .body(sdpOffer)
                .build();

        SipResponse anncResponse = client.send(anncInvite, serverAddress).block(Duration.ofSeconds(4));
        assertNotNull(anncResponse);
        assertEquals(200, anncResponse.getStatusCode(), "Announcement service should accept call with 200 OK");
        assertNotNull(anncResponse.getBodyAsString(), "Expected SDP answer in 200 OK");
        assertTrue(anncResponse.getBodyAsString().contains("m=audio"));

        // 4. Send ACK to start playback
        client.sendAck(anncInvite, anncResponse, serverAddress).block(Duration.ofSeconds(2));
    }
}
