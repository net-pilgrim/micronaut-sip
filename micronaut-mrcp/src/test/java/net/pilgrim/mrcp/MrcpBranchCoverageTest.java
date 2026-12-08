package net.pilgrim.mrcp;

import net.pilgrim.mrcp.codec.MrcpMessageParser;
import net.pilgrim.mrcp.message.*;
import net.pilgrim.mrcp.mistral.MockMistralAudioClient;
import net.pilgrim.mrcp.resource.*;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MrcpBranchCoverageTest {

    @Test
    void testMrcpHeadersCoverage() {
        MrcpHeaders headers = new MrcpHeaders();
        headers.set("content-type", "application/sdp");
        assertEquals("application/sdp", headers.get("CONTENT-TYPE"));
        assertEquals("application/sdp", headers.get("Content-Type"));
        assertTrue(headers.contains("Content-Type"));
        assertTrue(headers.contains("content-type"));
        assertFalse(headers.contains("Non-Existent"));
        assertNull(headers.get(null));
        assertFalse(headers.contains(null));
        assertTrue(headers.getAll(null).isEmpty());
        assertTrue(headers.getAll("Non-Existent").isEmpty());
        assertNull(headers.get("Non-Existent"));

        headers.add("Accept", "text/plain");
        headers.add("accept", "application/nlsml+xml");
        List<String> accepts = headers.getAll("ACCEPT");
        assertEquals(2, accepts.size());
        assertEquals("text/plain", accepts.get(0));
        assertEquals("application/nlsml+xml", accepts.get(1));

        MrcpHeaders copy = new MrcpHeaders(headers);
        assertEquals("application/sdp", copy.get("Content-Type"));
        assertEquals(2, copy.getAll("Accept").size());

        MrcpHeaders nullCopy = new MrcpHeaders(null);
        assertFalse(nullCopy.contains("Content-Type"));

        headers.set("Content-Length", "invalid");
        assertEquals(0, headers.getContentLength());
        headers.setContentLength(150);
        assertEquals(150, headers.getContentLength());

        headers.set("Confidence-Threshold", "bad");
        assertEquals(0.5f, headers.getConfidenceThreshold());
        headers.setConfidenceThreshold(0.85f);
        assertEquals(0.85f, headers.getConfidenceThreshold(), 0.001f);

        headers.set("No-Input-Timeout", "bad");
        assertEquals(5000L, headers.getNoInputTimeout());
        headers.setNoInputTimeout(3000L);
        assertEquals(3000L, headers.getNoInputTimeout());

        headers.set("Speech-Language", "fr-FR");
        assertEquals("fr-FR", headers.getSpeechLanguage());

        headers.set("Voice-Name", "fr_voice");
        assertEquals("fr_voice", headers.getVoiceName());

        headers.set("Completion-Cause", "000 success");
        assertEquals("000 success", headers.getCompletionCause());

        headers.set("Kill-On-Barge-In", "true");
        assertTrue(headers.isKillOnBargeIn());
        headers.setKillOnBargeIn(false);
        assertFalse(headers.isKillOnBargeIn());

        MrcpChannelId channelId = new MrcpChannelId("test-ch-1", MrcpResourceType.SPEECHRECOG);
        headers.setChannelIdentifier(channelId);
        assertEquals(channelId, headers.getChannelIdentifier());
        headers.setChannelIdentifier(null);
        assertNull(headers.getChannelIdentifier());

        headers.setContentType(null);
        assertNull(headers.getContentType());
        headers.setContentId("id-1");
        assertEquals("id-1", headers.getContentId());
        headers.setContentId(null);
        assertNull(headers.getContentId());

        Iterator<Map.Entry<String, String>> it = headers.iterator();
        assertTrue(it.hasNext());
        assertNotNull(headers.asSingleValueMap());
        assertNotNull(headers.toString());

        headers.remove("Content-Type");
        assertNull(headers.get("Content-Type"));
        headers.remove(null);

        headers.clear();
        assertFalse(headers.contains("Accept"));
    }

    @Test
    void testMrcpMessageParserCoverage() {
        String reqStr = "MRCP/2.0 120 DEFINE-GRAMMAR 1\r\nContent-Type: text/uri-list\r\nContent-Length: 10\r\n\r\nhttp://foo";
        MrcpMessage parsedReq = MrcpMessageParser.parse(reqStr);
        assertNotNull(parsedReq);
        assertEquals(MrcpMessageType.REQUEST, parsedReq.getMessageType());
        assertEquals(1, ((MrcpRequest) parsedReq).getRequestId());

        String respStr = "MRCP/2.0 80 1 200 COMPLETE\nContent-Type: text/plain\n\nOK";
        MrcpMessage parsedResp = MrcpMessageParser.parse(respStr.getBytes(StandardCharsets.UTF_8));
        assertNotNull(parsedResp);
        assertEquals(MrcpMessageType.RESPONSE, parsedResp.getMessageType());

        String eventStr = "MRCP/2.0 90 START-OF-INPUT 1 IN-PROGRESS\r\n\r\n";
        MrcpMessage parsedEvent = MrcpMessageParser.parse(eventStr.getBytes(StandardCharsets.UTF_8), 0, eventStr.length());
        assertNotNull(parsedEvent);
        assertEquals(MrcpMessageType.EVENT, parsedEvent.getMessageType());

        assertThrows(IllegalArgumentException.class, () -> MrcpMessageParser.parse((byte[]) null));
        assertThrows(IllegalArgumentException.class, () -> MrcpMessageParser.parse(new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> MrcpMessageParser.parse(null, 0, 10));
        assertThrows(IllegalArgumentException.class, () -> MrcpMessageParser.parse(new byte[10], 0, 0));
        assertThrows(IllegalArgumentException.class, () -> MrcpMessageParser.parse("NO_CRLF_HERE"));
        assertThrows(IllegalArgumentException.class, () -> MrcpMessageParser.parse((String) null));
        assertThrows(IllegalArgumentException.class, () -> MrcpMessageParser.parse("MRCP/2.0\r\n\r\n"));
        assertThrows(IllegalArgumentException.class, () -> MrcpMessageParser.parse("MRCP/2.0 bad_len DEFINE-GRAMMAR 1\r\n\r\n"));
    }

    @Test
    void testMrcpChannelManagerCoverage() {
        MockMistralAudioClient mistralClient = new MockMistralAudioClient();
        MrcpChannelManager manager = new MrcpChannelManager(mistralClient);

        assertNull(manager.getResource(null));
        assertNull(manager.getOrCreateResource(null));
        assertNull(manager.unregisterResource(null));

        SpeechSynthesizerResource synth = manager.createSynthesizer();
        assertNotNull(synth);
        assertEquals(synth, manager.getResource(synth.getChannelId()));
        assertEquals(synth, manager.getOrCreateResource(synth.getChannelId()));

        SpeechRecognizerResource recog = manager.createRecognizer();
        assertNotNull(recog);
        assertEquals(recog, manager.getResource(recog.getChannelId()));
        assertEquals(recog, manager.getOrCreateResource(recog.getChannelId()));

        assertThrows(IllegalArgumentException.class, () -> MrcpChannelId.parse(null));
        assertThrows(IllegalArgumentException.class, () -> MrcpChannelId.parse(""));
        assertThrows(IllegalArgumentException.class, () -> MrcpChannelId.parse("invalid-format"));
        assertThrows(IllegalArgumentException.class, () -> MrcpChannelId.parse("id@unknown"));

        assertFalse(manager.getActiveResources().isEmpty());

        assertEquals(synth, manager.unregisterResource(synth.getChannelId()));
        assertNull(manager.getResource(synth.getChannelId()));

        manager.closeAll();
        assertTrue(manager.getActiveResources().isEmpty());

        manager.registerResource(null);
    }

    @Test
    void testSpeechRecognizerResourceExtraMethods() {
        MockMistralAudioClient mistralClient = new MockMistralAudioClient();
        MrcpChannelId channelId = new MrcpChannelId("recog-ex-1", MrcpResourceType.SPEECHRECOG);
        SpeechRecognizerResource recog = new SpeechRecognizerResource(channelId, mistralClient);

        MrcpRequest defReq = new MrcpRequest("DEFINE-GRAMMAR", 1);
        defReq.getHeaders().setContentId("grammar-1");
        defReq.setBody("syntax = root;", "text/uri-list");
        StepVerifier.create(recog.handleRequest(defReq, null))
                .assertNext(resp -> assertEquals(MrcpStatusCode.SUCCESS, resp.getStatusCode()))
                .verifyComplete();

        MrcpRequest interpReq = new MrcpRequest("INTERPRET", 2);
        interpReq.setBody("hello world", "text/plain");
        StepVerifier.create(recog.handleRequest(interpReq, null))
                .assertNext(resp -> assertEquals(MrcpStatusCode.SUCCESS, resp.getStatusCode()))
                .verifyComplete();

        MrcpRequest timersReq = new MrcpRequest("START-INPUT-TIMERS", 3);
        StepVerifier.create(recog.handleRequest(timersReq, null))
                .assertNext(resp -> assertEquals(MrcpStatusCode.SUCCESS, resp.getStatusCode()))
                .verifyComplete();

        MrcpRequest setReq = new MrcpRequest("SET-PARAMS", 4);
        setReq.getHeaders().setConfidenceThreshold(0.9f);
        setReq.getHeaders().setNoInputTimeout(4000L);
        setReq.getHeaders().setSpeechLanguage("es-ES");
        StepVerifier.create(recog.handleRequest(setReq, null))
                .assertNext(resp -> assertEquals(MrcpStatusCode.SUCCESS, resp.getStatusCode()))
                .verifyComplete();

        MrcpRequest getReq = new MrcpRequest("GET-PARAMS", 5);
        StepVerifier.create(recog.handleRequest(getReq, null))
                .assertNext(resp -> {
                    assertEquals(MrcpStatusCode.SUCCESS, resp.getStatusCode());
                    assertEquals(0.9f, resp.getHeaders().getConfidenceThreshold(), 0.001f);
                    assertEquals(4000L, resp.getHeaders().getNoInputTimeout());
                    assertEquals("es-ES", resp.getHeaders().getSpeechLanguage());
                })
                .verifyComplete();

        MrcpRequest stopReq = new MrcpRequest("STOP", 6);
        StepVerifier.create(recog.handleRequest(stopReq, null))
                .assertNext(resp -> assertEquals(MrcpStatusCode.SUCCESS, resp.getStatusCode()))
                .verifyComplete();

        MrcpRequest badReq = new MrcpRequest("UNSUPPORTED-METHOD", 7);
        StepVerifier.create(recog.handleRequest(badReq, null))
                .assertNext(resp -> assertEquals(MrcpStatusCode.METHOD_NOT_ALLOWED, resp.getStatusCode()))
                .verifyComplete();

        recog.close();
    }

    @Test
    void testSpeechSynthesizerResourceExtraMethods() {
        MockMistralAudioClient mistralClient = new MockMistralAudioClient();
        MrcpChannelId channelId = new MrcpChannelId("synth-ex-1", MrcpResourceType.SPEECHSYNTH);
        SpeechSynthesizerResource synth = new SpeechSynthesizerResource(channelId, mistralClient);

        MrcpRequest pauseReq = new MrcpRequest("PAUSE", 1);
        StepVerifier.create(synth.handleRequest(pauseReq, null))
                .assertNext(resp -> assertEquals(MrcpStatusCode.SUCCESS, resp.getStatusCode()))
                .verifyComplete();

        MrcpRequest resumeReq = new MrcpRequest("RESUME", 2);
        StepVerifier.create(synth.handleRequest(resumeReq, null))
                .assertNext(resp -> assertEquals(MrcpStatusCode.SUCCESS, resp.getStatusCode()))
                .verifyComplete();

        MrcpRequest setReq = new MrcpRequest("SET-PARAMS", 3);
        setReq.getHeaders().setVoiceName("fr_voice");
        setReq.getHeaders().setSpeechLanguage("fr-FR");
        StepVerifier.create(synth.handleRequest(setReq, null))
                .assertNext(resp -> assertEquals(MrcpStatusCode.SUCCESS, resp.getStatusCode()))
                .verifyComplete();

        MrcpRequest getReq = new MrcpRequest("GET-PARAMS", 4);
        StepVerifier.create(synth.handleRequest(getReq, null))
                .assertNext(resp -> {
                    assertEquals(MrcpStatusCode.SUCCESS, resp.getStatusCode());
                    assertEquals("fr_voice", resp.getHeaders().getVoiceName());
                    assertEquals("fr-FR", resp.getHeaders().getSpeechLanguage());
                })
                .verifyComplete();

        MrcpRequest bargeReq = new MrcpRequest("BARGE-IN-OCCURRED", 5);
        StepVerifier.create(synth.handleRequest(bargeReq, null))
                .assertNext(resp -> assertEquals(MrcpStatusCode.SUCCESS, resp.getStatusCode()))
                .verifyComplete();

        MrcpRequest badReq = new MrcpRequest("BAD-METHOD", 6);
        StepVerifier.create(synth.handleRequest(badReq, null))
                .assertNext(resp -> assertEquals(MrcpStatusCode.METHOD_NOT_ALLOWED, resp.getStatusCode()))
                .verifyComplete();

        synth.close();
    }
}
