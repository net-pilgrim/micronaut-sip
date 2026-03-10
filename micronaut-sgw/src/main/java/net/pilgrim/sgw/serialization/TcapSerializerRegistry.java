package net.pilgrim.sgw.serialization;

import io.micronaut.core.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import net.pilgrim.sgw.config.SignallingGatewayConfiguration;
import net.pilgrim.sip.model.SipHeaders;
import net.pilgrim.sip.model.SipRequest;

import java.util.*;

/**
 * Registry and content-negotiation resolver for pluggable {@link TcapSerializer} strategies.
 */
@Singleton
public class TcapSerializerRegistry {

    private final Map<TcapSerializationFormat, TcapSerializer> byFormat = new EnumMap<>(TcapSerializationFormat.class);
    private final List<TcapSerializer> serializers;
    private final SignallingGatewayConfiguration config;

    public TcapSerializerRegistry() {
        this(List.of(
                new FullJsonTcapSerializer(),
                new JsonBinaryInapTcapSerializer(),
                new FullBinaryTcapSerializer()
        ), new SignallingGatewayConfiguration());
    }

    @Inject
    public TcapSerializerRegistry(@Nullable List<TcapSerializer> serializers,
                                  @Nullable SignallingGatewayConfiguration config) {
        this.config = config != null ? config : new SignallingGatewayConfiguration();
        List<TcapSerializer> list = (serializers != null && !serializers.isEmpty())
                ? serializers
                : List.of(new FullJsonTcapSerializer(), new JsonBinaryInapTcapSerializer(), new FullBinaryTcapSerializer());
        // Check more-specific formats (hybrid, binary) before generic application/json when matching Content-Type
        this.serializers = list.stream()
                .sorted(Comparator.comparingInt(s -> switch (s.format()) {
                    case JSON_BINARY_INAP -> 0;
                    case FULL_BINARY -> 1;
                    case FULL_JSON -> 2;
                }))
                .toList();
        for (TcapSerializer s : this.serializers) {
            byFormat.put(s.format(), s);
        }
    }

    public TcapSerializer get(TcapSerializationFormat format) {
        TcapSerializer s = byFormat.get(format);
        if (s == null) {
            throw new IllegalArgumentException("No TcapSerializer registered for format: " + format);
        }
        return s;
    }

    public TcapSerializer getDefault() {
        TcapSerializationFormat fmt = config.getSerializationFormat() != null
                ? config.getSerializationFormat()
                : TcapSerializationFormat.FULL_JSON;
        return get(fmt);
    }

    /**
     * Resolves the serializer for an inbound SIP request based on Content-Type, falling back to
     * raw byte sniffing (ASN.1 BER package tag vs JSON '{') and finally the configured default.
     */
    public TcapSerializer resolveForRequest(SipRequest request) {
        if (request == null) {
            return getDefault();
        }
        return resolveForContentType(request.getContentType(), request.getBody());
    }

    public TcapSerializer resolveForContentType(@Nullable String contentType, @Nullable byte[] rawBody) {
        if (contentType != null && !contentType.isBlank()) {
            for (TcapSerializer s : serializers) {
                if (s.supportsContentType(contentType)) {
                    return s;
                }
            }
        }
        if (rawBody != null && rawBody.length > 0) {
            byte first = rawBody[0];
            if (isTcapBerPackageTag(first)) {
                return get(TcapSerializationFormat.FULL_BINARY);
            }
            if (first == '{' || first == ' ' || first == '\n' || first == '\r' || first == '\t') {
                return get(TcapSerializationFormat.FULL_JSON);
            }
        }
        return getDefault();
    }

    /**
     * Resolves the serializer for an outbound SIP response: prefers explicit Accept header,
     * then matches the request's Content-Type, then falls back to the configured default.
     */
    public TcapSerializer resolveForResponse(SipRequest request) {
        if (request != null) {
            String accept = request.getHeaders().get(SipHeaders.ACCEPT);
            if (accept != null && !accept.isBlank()) {
                for (String part : accept.split(",")) {
                    String candidate = part.trim();
                    for (TcapSerializer s : serializers) {
                        if (s.supportsContentType(candidate)) {
                            return s;
                        }
                    }
                }
            }
            if (request.getContentType() != null && !request.getContentType().isBlank()) {
                for (TcapSerializer s : serializers) {
                    if (s.supportsContentType(request.getContentType())) {
                        return s;
                    }
                }
            }
            if (request.getBody() != null && request.getBody().length > 0 && isTcapBerPackageTag(request.getBody()[0])) {
                return get(TcapSerializationFormat.FULL_BINARY);
            }
        }
        return getDefault();
    }

    public String acceptHeaderValue() {
        return "application/json, application/tcap+json, application/tcap+json;payload=ber, application/vnd.3gpp.tcap, application/tcap+ber";
    }

    private static boolean isTcapBerPackageTag(byte b) {
        int u = b & 0xFF;
        // ITU-T Q.773 APPLICATION constructed tags: 0x61 (UNI), 0x62 (BEGIN), 0x64 (END), 0x65 (CONTINUE), 0x67 (ABORT)
        return u == 0x61 || u == 0x62 || u == 0x64 || u == 0x65 || u == 0x67;
    }
}
