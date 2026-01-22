package net.pilgrim.vxml.test;

import net.pilgrim.vxml.speech.AsrClient;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Zero-dependency {@link AsrClient} adapter for any OpenAI/Whisper-compatible HTTP transcription endpoint:
 * <ul>
 *   <li>Local {@code whisper.cpp --server} ({@code http://localhost:8080/inference})</li>
 *   <li>Local {@code faster-whisper-server} / {@code speaches} ({@code http://localhost:8000/v1/audio/transcriptions})</li>
 *   <li>Mistral Voxtral ({@code https://api.mistral.ai/v1/audio/transcriptions})</li>
 *   <li>OpenAI Whisper ({@code https://api.openai.com/v1/audio/transcriptions})</li>
 * </ul>
 * Encodes 8 kHz 16-bit mono PCM-16LE into a standard WAV file and submits it via {@code multipart/form-data}.
 */
public final class OpenAiCompatibleAsrClient implements AsrClient {

    private static final URI MISTRAL_URI = URI.create("https://api.mistral.ai/v1/audio/transcriptions");
    private static final URI OPENAI_URI = URI.create("https://api.openai.com/v1/audio/transcriptions");

    private final URI endpoint;
    private final String apiKey;
    private final String model;
    private final HttpClient httpClient;
    private final Duration timeout;

    private OpenAiCompatibleAsrClient(URI endpoint, String apiKey, String model, Duration timeout) {
        this.endpoint = Objects.requireNonNull(endpoint, "endpoint");
        this.apiKey = apiKey;
        this.model = model;
        this.timeout = timeout != null ? timeout : Duration.ofSeconds(15);
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    public static OpenAiCompatibleAsrClient localWhisper(URI endpoint) {
        return new OpenAiCompatibleAsrClient(endpoint, null, "whisper-1", Duration.ofSeconds(15));
    }

    public static OpenAiCompatibleAsrClient mistral(String apiKey) {
        return new OpenAiCompatibleAsrClient(MISTRAL_URI, apiKey, "voxtral-mini-latest", Duration.ofSeconds(20));
    }

    public static OpenAiCompatibleAsrClient openAi(String apiKey) {
        return new OpenAiCompatibleAsrClient(OPENAI_URI, apiKey, "whisper-1", Duration.ofSeconds(20));
    }

    public static OpenAiCompatibleAsrClient of(URI endpoint, String apiKey, String model) {
        return new OpenAiCompatibleAsrClient(endpoint, apiKey, model, Duration.ofSeconds(15));
    }

    /**
     * Auto-configures an ASR verifier from environment variables if set:
     * {@code VXML_ASR_URL} (with optional {@code VXML_ASR_API_KEY} / {@code VXML_ASR_MODEL}),
     * {@code MISTRAL_API_KEY}, or {@code OPENAI_API_KEY}.
     */
    public static Optional<OpenAiCompatibleAsrClient> fromEnvironment() {
        String customUrl = System.getenv("VXML_ASR_URL");
        if (customUrl != null && !customUrl.isBlank()) {
            String key = System.getenv("VXML_ASR_API_KEY");
            String model = System.getenv("VXML_ASR_MODEL");
            return Optional.of(of(URI.create(customUrl.trim()), key, model != null ? model : "whisper-1"));
        }
        String mistralKey = System.getenv("MISTRAL_API_KEY");
        if (mistralKey != null && !mistralKey.isBlank()) {
            return Optional.of(mistral(mistralKey.trim()));
        }
        String openAiKey = System.getenv("OPENAI_API_KEY");
        if (openAiKey != null && !openAiKey.isBlank()) {
            return Optional.of(openAi(openAiKey.trim()));
        }
        return Optional.empty();
    }

    @Override
    public Mono<String> recognize(byte[] pcmAudio, String grammar) {
        if (pcmAudio == null || pcmAudio.length == 0) {
            return Mono.just("");
        }
        return Mono.fromCallable(() -> transcribeBlocking(pcmAudio, grammar))
                .subscribeOn(Schedulers.boundedElastic());
    }

    private String transcribeBlocking(byte[] pcmAudio, String grammar) throws IOException, InterruptedException {
        byte[] wavBytes = VirtualVxmlMedia.encodeMonoWav(pcmAudio);
        String boundary = "----VxmlAsr" + UUID.randomUUID().toString().replace("-", "");
        byte[] body = buildMultipartBody(boundary, wavBytes, grammar);

        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(endpoint)
                .timeout(timeout)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));

        if (apiKey != null && !apiKey.isBlank()) {
            reqBuilder.header("Authorization", "Bearer " + apiKey);
        }

        HttpResponse<String> response = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("ASR endpoint " + endpoint + " returned HTTP " + response.statusCode() + ": " + response.body());
        }
        return extractText(response.body());
    }

    private byte[] buildMultipartBody(String boundary, byte[] wavBytes, String grammar) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (model != null && !model.isBlank()) {
            writeField(out, boundary, "model", model);
        }
        if (grammar != null && !grammar.isBlank()) {
            writeField(out, boundary, "prompt", grammar);
        }
        out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.write("Content-Disposition: form-data; name=\"file\"; filename=\"audio.wav\"\r\n".getBytes(StandardCharsets.UTF_8));
        out.write("Content-Type: audio/wav\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        out.write(wavBytes);
        out.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    private static void writeField(ByteArrayOutputStream out, String boundary, String name, String value) throws IOException {
        out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(value.getBytes(StandardCharsets.UTF_8));
        out.write("\r\n".getBytes(StandardCharsets.UTF_8));
    }

    static String extractText(String responseBody) {
        if (responseBody == null) {
            return "";
        }
        String trimmed = responseBody.trim();
        if (!trimmed.startsWith("{")) {
            return trimmed;
        }
        int keyIdx = trimmed.indexOf("\"text\"");
        if (keyIdx < 0) {
            return trimmed;
        }
        int colonIdx = trimmed.indexOf(':', keyIdx + 6);
        if (colonIdx < 0) {
            return "";
        }
        int startQuote = trimmed.indexOf('"', colonIdx + 1);
        if (startQuote < 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        boolean escaped = false;
        for (int i = startQuote + 1; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (escaped) {
                switch (c) {
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    default -> sb.append(c);
                }
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == '"') {
                break;
            } else {
                sb.append(c);
            }
        }
        return sb.toString().trim();
    }
}
