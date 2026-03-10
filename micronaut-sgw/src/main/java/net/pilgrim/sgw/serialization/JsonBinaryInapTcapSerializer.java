package net.pilgrim.sgw.serialization;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import net.pilgrim.sgw.asn1.BerCodec;
import net.pilgrim.sgw.asn1.BerTlv;
import net.pilgrim.sgw.asn1.tcap.TcapBerCodec;
import net.pilgrim.sgw.model.TcapComponent;
import net.pilgrim.sgw.model.TcapJsonCodec;
import net.pilgrim.sgw.model.TcapMessage;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Strategy 2: Hybrid JSON TCAP envelope with binary ASN.1 BER INAP/CAMEL component payloads.
 * <p>
 * On encode: keeps the JSON TCAP envelope (type, otid, dtid, dialogue, component headers), strips
 * JSON {@code parameters}, and encodes the INAP/CAMEL parameter TLV into {@code berBase64}.
 * On decode: parses the JSON envelope and decodes {@code berBase64} (or {@code berHex}) back into
 * structured {@code parameters} so downstream handlers can inspect them uniformly.
 */
@Singleton
public class JsonBinaryInapTcapSerializer implements TcapSerializer {

    public static final String CONTENT_TYPE = "application/tcap+json;payload=ber";
    private static final Set<String> SUPPORTED = Set.of(
            "application/tcap+json;payload=ber",
            "application/vnd.tcap.json-ber"
    );

    private final TcapJsonCodec jsonCodec;

    public JsonBinaryInapTcapSerializer() {
        this(new TcapJsonCodec());
    }

    @Inject
    public JsonBinaryInapTcapSerializer(TcapJsonCodec jsonCodec) {
        this.jsonCodec = jsonCodec != null ? jsonCodec : new TcapJsonCodec();
    }

    @Override
    public TcapSerializationFormat format() {
        return TcapSerializationFormat.JSON_BINARY_INAP;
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
        TcapMessage hybrid = toHybridCopy(message);
        return jsonCodec.encode(hybrid).getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public TcapMessage decode(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("Empty hybrid TCAP payload");
        }
        TcapMessage msg = jsonCodec.decode(new String(payload, StandardCharsets.UTF_8));
        if (msg.getComponents() != null) {
            for (TcapComponent c : msg.getComponents()) {
                byte[] berBytes = extractBerBytes(c);
                if (berBytes != null && berBytes.length > 0 && (c.getParameters() == null || c.getParameters().isEmpty())) {
                    BerTlv tlv = BerCodec.decode(berBytes);
                    c.setParameters(TcapBerCodec.decodeParameters(c.getOperation(), tlv));
                }
            }
        }
        return msg;
    }

    private static TcapMessage toHybridCopy(TcapMessage src) {
        if (src == null) {
            return null;
        }
        TcapMessage copy = new TcapMessage(src.getType());
        copy.setOtid(src.getOtid());
        copy.setDtid(src.getDtid());
        copy.setDialogue(src.getDialogue());
        copy.setAbortReason(src.getAbortReason());
        copy.setAbortSource(src.getAbortSource());

        if (src.getComponents() != null) {
            List<TcapComponent> comps = new ArrayList<>(src.getComponents().size());
            for (TcapComponent c : src.getComponents()) {
                TcapComponent cc = new TcapComponent();
                cc.setType(c.getType());
                cc.setInvokeId(c.getInvokeId());
                cc.setLinkedId(c.getLinkedId());
                cc.setOperation(c.getOperation());
                cc.setErrorCode(c.getErrorCode());
                cc.setErrorParameters(c.getErrorParameters());
                cc.setProblem(c.getProblem());

                byte[] berBytes = extractBerBytes(c);
                if (berBytes == null && c.getParameters() != null && !c.getParameters().isEmpty()) {
                    BerTlv encoded = TcapBerCodec.encodeParameters(c.getOperation(), c.getParameters());
                    berBytes = encoded.encode();
                }

                // Hybrid format: binary INAP payload in berBase64, no text parameters map
                cc.setParameters(new LinkedHashMap<>());
                cc.setBerHex(null);
                cc.setBerBase64(berBytes != null ? Base64.getEncoder().encodeToString(berBytes) : null);
                comps.add(cc);
            }
            copy.setComponents(comps);
        }
        return copy;
    }

    private static byte[] extractBerBytes(TcapComponent c) {
        if (c.getBerBase64() != null && !c.getBerBase64().isBlank()) {
            return Base64.getDecoder().decode(c.getBerBase64().trim());
        }
        if (c.getBerHex() != null && !c.getBerHex().isBlank()) {
            return BerTlv.hexToBytes(c.getBerHex().trim());
        }
        return null;
    }
}
