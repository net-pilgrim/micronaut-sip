package net.pilgrim.webrtc;

import io.micronaut.websocket.WebSocketSession;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Publisher;
import reactor.core.publisher.Mono;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class WebRtcVxmlMediaTest {

    private static WebSocketSession stubSession(List<String> sentMessages) {
        return (WebSocketSession) Proxy.newProxyInstance(
                WebSocketSession.class.getClassLoader(),
                new Class<?>[]{WebSocketSession.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isOpen" -> true;
                    case "sendSync" -> {
                        sentMessages.add(String.valueOf(args[0]));
                        yield null;
                    }
                    case "sendAsync" -> {
                        sentMessages.add(String.valueOf(args[0]));
                        yield java.util.concurrent.CompletableFuture.completedFuture(args[0]);
                    }
                    case "send" -> {
                        sentMessages.add(String.valueOf(args[0]));
                        yield (Publisher<Object>) Mono.just(args[0]);
                    }
                    default -> null;
                }
        );
    }

    @Test
    void testRecordingDtmfVideoAndAudioStreaming() throws Exception {
        List<String> sent = Collections.synchronizedList(new ArrayList<>());
        WebRtcVxmlMedia media = new WebRtcVxmlMedia(stubSession(sent));

        // Recording lifecycle
        assertFalse(media.isRecording());
        media.startRecording();
        assertTrue(media.isRecording());
        media.onIncomingAudio(new byte[]{1, 2, 3, 4});
        media.onIncomingAudio(new byte[]{5, 6});
        byte[] recorded = media.stopRecording();
        assertFalse(media.isRecording());
        assertArrayEquals(new byte[]{1, 2, 3, 4, 5, 6}, recorded);

        // DTMF listener
        AtomicReference<Character> digit = new AtomicReference<>();
        media.setDtmfListener(digit::set);
        media.onDtmf('7');
        assertEquals('7', digit.get());

        // Video show / clear
        media.showVideo(new byte[]{10, 20}, "image/png");
        media.clearVideo();
        assertTrue(sent.stream().anyMatch(m -> m.contains("\"type\":\"video\"")));
        assertTrue(sent.stream().anyMatch(m -> m.contains("\"type\":\"clearVideo\"")));

        // Audio playback completion
        CountDownLatch done = new CountDownLatch(1);
        media.playAudio(new byte[320], true, done::countDown);
        assertTrue(media.isBargeInAllowed());
        assertTrue(done.await(1, TimeUnit.SECONDS));
        assertFalse(media.isAudioPlaying());
        assertTrue(sent.stream().anyMatch(m -> m.contains("\"type\":\"audio\"")));
    }
}
