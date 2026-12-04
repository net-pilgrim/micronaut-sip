package net.pilgrim.vxml.test;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class OpenAiCompatibleAsrClientTest {

    @Test
    void testHttpMultipartWavUploadAndFuzzyUtteranceVerification() throws Exception {
        AtomicReference<String> capturedAuth = new AtomicReference<>();
        AtomicReference<byte[]> capturedBody = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/audio/transcriptions", exchange -> {
            capturedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            capturedBody.set(exchange.getRequestBody().readAllBytes());
            byte[] resp = "{\"text\": \"Press one for sales, or two for support.\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();

        try {
            URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/audio/transcriptions");
            OpenAiCompatibleAsrClient asr = OpenAiCompatibleAsrClient.of(endpoint, "test-secret-key", "whisper-1");

            String xml = """
                    <vxml version="2.1">
                      <menu id="main">
                        <prompt bargein="true">Press 1 for Sales or 2 for Support</prompt>
                        <choice dtmf="1" next="#done"/>
                      </menu>
                      <form id="done">
                        <block><exit/></block>
                      </form>
                    </vxml>
                    """;

            VxmlCall.fromXml(xml)
                    .withCallId("asr-http-verify")
                    .withVerifierAsr(asr)
                    .dial()
                    .waitForPromptEnd(Duration.ofSeconds(3))
                    .expectHeard("press one for sales")
                    .expectHeardFuzzy("Press 1 for Sales or 2 for Support", 0.85)
                    .pressDtmf('1')
                    .expectExit();

            assertEquals("Bearer test-secret-key", capturedAuth.get());
            String bodyAscii = new String(capturedBody.get(), StandardCharsets.ISO_8859_1);
            assertTrue(bodyAscii.contains("name=\"model\"\r\n\r\nwhisper-1"));
            assertTrue(bodyAscii.contains("filename=\"audio.wav\""));
            assertTrue(bodyAscii.contains("RIFF") && bodyAscii.contains("WAVE"), "Multipart upload must contain WAV header");
        } finally {
            server.stop(0);
        }
    }
}
