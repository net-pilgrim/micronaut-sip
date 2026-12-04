package net.pilgrim.sgw.serialization;

import jakarta.inject.Singleton;
import net.pilgrim.sgw.asn1.tcap.TcapBerCodec;
import net.pilgrim.sgw.model.TcapMessage;

import java.util.Set;

/**
 * Strategy 3: Full binary ITU-T Q.773 ASN.1 BER TCAP (envelope + INAP/CAMEL payloads).
 */
@Singleton
public class FullBinaryTcapSerializer implements TcapSerializer {

    public static final String CONTENT_TYPE = "application/vnd.3gpp.tcap";
    private static final Set<String> SUPPORTED = Set.of(
            "application/vnd.3gpp.tcap",
            "application/tcap+ber",
            "application/ber",
            "application/octet-stream"
    );

    @Override
    public TcapSerializationFormat format() {
        return TcapSerializationFormat.FULL_BINARY;
    }

    @Override
    public String contentType() {
        return CONTENT_TYPE;
    }

    @Override
    public Set<String> supportedContentTypes() {
        return SUPPORTED;
    }

    @Override
    public byte[] encode(TcapMessage message) {
        return TcapBerCodec.encode(message);
    }

    @Override
    public TcapMessage decode(byte[] payload) {
        return TcapBerCodec.decode(payload);
    }
}
