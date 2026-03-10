package net.pilgrim.sgw.scp.sip;

import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import jakarta.inject.Inject;
import net.pilgrim.sgw.config.SignallingGatewayConfiguration;
import net.pilgrim.sgw.model.TcapMessage;
import net.pilgrim.sgw.model.TcapMessageType;
import net.pilgrim.sgw.service.TcapDialogueManager;
import net.pilgrim.sip.router.SipDispatcher;
import net.pilgrim.sip.transport.SipNettyServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

@MicronautTest
class ScpSipClientTest {

    @Inject
    SipNettyServer server;

    @Inject
    ScpSipClient scpSipClient;

    @Inject
    SipDispatcher dispatcher;

    @Inject
    TcapDialogueManager dialogueManager;

    @BeforeEach
    @AfterEach
    void cleanup() {
        dispatcher.clearTimerCaches();
        dialogueManager.clearAll();
    }

    @Test
    void testSendInitialDpToGateway() {
        String targetUri = "sip:sgw@127.0.0.1:" + server.getPort();

        // Gateway controller acts as terminating endpoint responding to InitialDP
        TcapMessage response = scpSipClient.sendInitialDp(targetUri, 1, "33612345678", "33698765432")
                .block(Duration.ofSeconds(4));

        assertNotNull(response, "Expected non-null TcapMessage from SCP/SGW");
        assertEquals(TcapMessageType.TC_CONTINUE, response.getType());
        assertFalse(response.getComponents().isEmpty());
    }
}
