package net.pilgrim.msml.engine;

import io.micronaut.core.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import net.pilgrim.vxml.storage.MediaProtocolRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.util.Locale;
import java.util.Set;

/**
 * Loads and persists audio content for MSML {@code <play>} and {@code <record>} elements
 * with URI scheme allowlisting and path-traversal validation.
 */
@Singleton
public class MsmlAudioLoader {

    private static final Logger LOG = LoggerFactory.getLogger(MsmlAudioLoader.class);
    private static final Set<String> ALLOWED_READ_SCHEMES = Set.of("prov", "tone", "tts", "classpath", "http", "https", "file");
    private static final Set<String> ALLOWED_WRITE_SCHEMES = Set.of("prov", "file");

    private final MediaProtocolRegistry protocolRegistry;

    public MsmlAudioLoader() {
        this(null);
    }

    @Inject
    public MsmlAudioLoader(@Nullable MediaProtocolRegistry protocolRegistry) {
        this.protocolRegistry = protocolRegistry != null ? protocolRegistry : new MediaProtocolRegistry();
    }

    public MediaProtocolRegistry getProtocolRegistry() {
        return protocolRegistry;
    }

    public static void validateReadUri(URI uri) {
        validateUri(uri, ALLOWED_READ_SCHEMES, "play");
    }

    public static void validateWriteUri(URI uri) {
        validateUri(uri, ALLOWED_WRITE_SCHEMES, "record");
    }

    private static void validateUri(URI uri, Set<String> allowedSchemes, String op) {
        if (uri == null) {
            throw new SecurityException("MSML " + op + " URI must not be null");
        }
        String raw = uri.toString();
        if (raw.indexOf('\0') >= 0 || raw.indexOf('\\') >= 0) {
            throw new SecurityException("MSML " + op + " URI contains forbidden character: " + raw);
        }
        String scheme = uri.getScheme();
        if (scheme == null || !allowedSchemes.contains(scheme.toLowerCase(Locale.ROOT))) {
            throw new SecurityException("MSML " + op + " URI scheme not allowed: " + scheme);
        }
        String pathPart = uri.getRawPath() != null ? uri.getRawPath() : uri.getRawSchemeSpecificPart();
        if (pathPart != null) {
            for (String segment : pathPart.split("/")) {
                if ("..".equals(segment)) {
                    throw new SecurityException("Path traversal forbidden in MSML " + op + " URI: " + raw);
                }
            }
        }
    }

    public byte[] loadAudio(URI uri) {
        if (uri == null) return new byte[0];
        validateReadUri(uri);
        return protocolRegistry.read(uri);
    }

    public byte[] loadAudio(String uriStr) {
        if (uriStr == null || uriStr.isBlank()) return new byte[0];
        return loadAudio(URI.create(uriStr.trim()));
    }

    public void saveAudio(URI dest, byte[] wavBytes, String contentType) throws IOException {
        validateWriteUri(dest);
        protocolRegistry.write(dest, wavBytes, contentType);
    }
}
