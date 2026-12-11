package net.pilgrim.vxml.storage;

import io.micronaut.core.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import net.pilgrim.vxml.speech.TtsClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Protocol handler for synthetic Text-to-Speech audio prompts ({@code tts:<prompt_text>}).
 */
@Singleton
public class TtsProtocolHandler implements MediaProtocolHandler {

    private static final Logger LOG = LoggerFactory.getLogger(TtsProtocolHandler.class);
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);

    private final TtsClient ttsClient;

    public TtsProtocolHandler() {
        this(null);
    }

    @Inject
    public TtsProtocolHandler(@Nullable TtsClient ttsClient) {
        this.ttsClient = ttsClient;
    }

    @Override
    public String getScheme() {
        return "tts";
    }

    @Override
    public Mono<byte[]> readAsync(URI uri) {
        Objects.requireNonNull(uri, "uri must not be null");
        String text = extractText(uri);
        if (ttsClient == null) {
            LOG.warn("No TtsClient available to synthesize: {}", text);
            return Mono.just(new byte[0]);
        }
        return ttsClient.synthesize(text, null, null)
                .timeout(DEFAULT_TIMEOUT)
                .defaultIfEmpty(new byte[0])
                .onErrorResume(e -> {
                    LOG.warn("Failed synthesizing TTS text: {}", text, e);
                    return Mono.just(new byte[0]);
                });
    }

    /**
     * Non-blocking fast path for synchronous {@link TtsClient} implementations (e.g. {@code Mono.just}).
     * For asynchronous {@link TtsClient} backends, callers must use {@link #readAsync(URI)}.
     */
    @Override
    public byte[] read(URI uri) throws IOException {
        Objects.requireNonNull(uri, "uri must not be null");
        String text = extractText(uri);
        if (ttsClient == null) {
            LOG.warn("No TtsClient available to synthesize: {}", text);
            return new byte[0];
        }

        AtomicReference<byte[]> result = new AtomicReference<>(new byte[0]);
        AtomicReference<Throwable> error = new AtomicReference<>();
        AtomicBoolean completed = new AtomicBoolean(false);

        Disposable subscription = ttsClient.synthesize(text, null, null).subscribe(
                bytes -> {
                    if (bytes != null) {
                        result.set(bytes);
                    }
                },
                err -> {
                    error.set(err);
                    completed.set(true);
                },
                () -> completed.set(true)
        );

        if (!completed.get()) {
            subscription.dispose();
            throw new IOException("Asynchronous TtsClient cannot be resolved synchronously via read(URI); use readAsync(URI)");
        }
        if (error.get() != null) {
            LOG.warn("Failed synthesizing TTS text: {}", text, error.get());
            return new byte[0];
        }
        return result.get();
    }

    private static String extractText(URI uri) {
        String uriStr = uri.toString();
        return uriStr.startsWith("tts:") ? uriStr.substring(4).trim() : uriStr;
    }
}
