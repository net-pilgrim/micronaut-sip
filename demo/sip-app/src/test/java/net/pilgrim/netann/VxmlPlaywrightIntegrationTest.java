package net.pilgrim.netann;

import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import jakarta.inject.Inject;
import net.pilgrim.sip.client.ReactiveSipClient;
import net.pilgrim.sip.transport.SipNettyServer;
import net.pilgrim.vxml.test.SipRtpVxmlCall;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

@MicronautTest(environments = "test")
class VxmlPlaywrightIntegrationTest {

    @Inject
    SipNettyServer server;

    @Inject
    ReactiveSipClient client;

    @Test
    void testWireLevelSipRtpVxmlCallWithDecodedAudioAndDtmf(@TempDir Path tempDir) throws Exception {
        InetSocketAddress serverAddress = new InetSocketAddress("127.0.0.1", server.getPort());
        Path wavPath = tempDir.resolve("wire-call.wav");

        try (SipRtpVxmlCall call = SipRtpVxmlCall.dial(client, serverAddress, "classpath:vxml/sample_menu.vxml")
                .withCallId("pw-wire-e2e")
                .connect()) {

            call.waitForAudio(Duration.ofSeconds(3))
                    .waitForAudioDuration(Duration.ofMillis(80), Duration.ofSeconds(3))
                    .expectNoClipping()
                    .expectHeard("audio received", (pcm, grammar) ->
                            Mono.just(pcm.length > 0 ? "audio received (" + pcm.length + " bytes)" : ""))
                    .pressDtmfInfo('1')
                    .pressDtmfRtp('2')
                    .exportWav(wavPath);

            assertTrue(call.getPacketsReceived() > 0, "Expected RTP packets from VXML server");
            assertTrue(call.getCapturedIvrPcm().length >= 80 * 16, "Expected decoded PCM-16LE wire audio");
            assertTrue(Files.exists(wavPath));

            byte[] wav = Files.readAllBytes(wavPath);
            assertEquals("RIFF", new String(wav, 0, 4, StandardCharsets.US_ASCII));
            assertEquals("WAVE", new String(wav, 8, 4, StandardCharsets.US_ASCII));
        }
    }
}
