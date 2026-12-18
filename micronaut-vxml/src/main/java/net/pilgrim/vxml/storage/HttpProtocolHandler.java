package net.pilgrim.vxml.storage;

import io.micronaut.core.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import net.pilgrim.vxml.config.VxmlConfiguration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.Map;
import java.util.Objects;

/**
 * Protocol handler for remote HTTP and HTTPS audio resources enforcing {@link VxmlConfiguration}
 * SSRF, allowlist, and size controls with DNS-pinned outbound connections.
 */
@Singleton
public class HttpProtocolHandler implements MediaProtocolHandler {

    private static final Logger LOG = LoggerFactory.getLogger(HttpProtocolHandler.class);
    private static final int MAX_AUDIO_BYTES = 10 * 1024 * 1024;

    private final VxmlConfiguration config;

    public HttpProtocolHandler() {
        this(new VxmlConfiguration());
    }

    @Inject
    public HttpProtocolHandler(@Nullable VxmlConfiguration config) {
        this.config = config != null ? config : new VxmlConfiguration();
    }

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
        if (!config.isHttpEnabled()) {
            throw new SecurityException("HTTP loading disabled by vxml.http-enabled=false");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new SecurityException("Invalid URI host: " + uri);
        }

        NetworkAddressGuard.assertAllowedHost(host, config.getAllowedHosts());

        int maxBytes = Math.min(MAX_AUDIO_BYTES, Math.max(1, config.getMaxDocumentSizeBytes()));
        NetworkAddressGuard.HttpFetchResult result = NetworkAddressGuard.fetchPinned(
                uri,
                config.isSsrfProtectionEnabled(),
                config.getHttpConnectTimeoutMs(),
                config.getHttpReadTimeoutMs(),
                maxBytes,
                Map.of()
        );
        if (result.statusCode() == 200) {
            return result.body();
        }
        LOG.warn("HTTP audio fetch for {} returned status {}", uri, result.statusCode());
        return new byte[0];
    }

    static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        return NetworkAddressGuard.readBounded(in, maxBytes);
    }
}
