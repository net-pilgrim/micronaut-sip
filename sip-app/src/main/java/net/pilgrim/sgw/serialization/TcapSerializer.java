package net.pilgrim.sgw.serialization;

import net.pilgrim.sgw.model.TcapMessage;

import java.util.Locale;
import java.util.Set;

/**
 * Pluggable serialization strategy for encoding and decoding {@link TcapMessage} payloads over SIP.
 */
public interface TcapSerializer {

    /**
     * Format identifier handled by this strategy.
     */
    TcapSerializationFormat format();

    /**
     * Primary SIP Content-Type emitted when encoding messages with this strategy.
     */
    String contentType();

    /**
     * All SIP Content-Type media values accepted by this strategy (normalized lowercase, no spaces).
     */
    Set<String> supportedContentTypes();

    /**
     * Encodes a {@link TcapMessage} to wire bytes.
     */
    byte[] encode(TcapMessage message);

    /**
     * Decodes wire bytes into a {@link TcapMessage}.
     */
    TcapMessage decode(byte[] payload);

    /**
     * Returns true if this strategy recognizes the given SIP Content-Type header value.
     */
    default boolean supportsContentType(String headerValue) {
        if (headerValue == null || headerValue.isBlank()) {
            return false;
        }
        String normalized = headerValue.toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
        if (supportedContentTypes().contains(normalized)) {
            return true;
        }
        int semi = normalized.indexOf(';');
        if (semi > 0) {
            String base = normalized.substring(0, semi);
            return supportedContentTypes().contains(base) && !normalized.contains("payload=ber");
        }
        return false;
    }
}
