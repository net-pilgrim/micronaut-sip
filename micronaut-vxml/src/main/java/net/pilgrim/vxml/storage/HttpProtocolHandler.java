package net.pilgrim.vxml.storage;

import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Objects;

/**
 * Protocol handler for remote HTTP and HTTPS audio resources.
 */
@Singleton
public class HttpProtocolHandler implements MediaProtocolHandler {

    private static final Logger LOG = LoggerFactory.getLogger(HttpProtocolHandler.class);
    private static final long MAX_AUDIO_BYTES = 10 * 1024 * 1024;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Override
    public String getScheme() {
        return "http";
    }

    @Override
    public boolean supportsRead(URI uri) {
        if (uri == null) return false;
        String s = uri.getScheme();
        return "http".equalsIgnoreCase(s) || "https".equalsIgnoreCase(s);
    }

    @Override
    public byte[] read(URI uri) throws IOException {
        Objects.requireNonNull(uri, "uri must not be null");
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new SecurityException("Invalid URI host: " + uri);
        }

        NetworkAddressGuard.assertPublicHost(host);

        try {
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(10))
                    .GET()
                    .build();
            HttpResponse<InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
            if (resp.statusCode() == 200) {
                try (InputStream in = resp.body()) {
                    return readBounded(in, (int) MAX_AUDIO_BYTES);
                }
            } else {
                LOG.warn("HTTP audio fetch for {} returned status {}", uri, resp.statusCode());
                return new byte[0];
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("HTTP audio fetch interrupted for " + uri, e);
        }
    }

    static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] data = new byte[8192];
        long totalBytes = 0;
        int nRead;
        while ((nRead = in.read(data, 0, data.length)) != -1) {
            totalBytes += nRead;
            if (totalBytes > maxBytes) {
                throw new IOException("HTTP response exceeds max size: " + maxBytes);
            }
            buffer.write(data, 0, nRead);
        }
        return buffer.toByteArray();
    }
}
