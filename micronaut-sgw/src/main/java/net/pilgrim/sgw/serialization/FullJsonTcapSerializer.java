package net.pilgrim.sgw.serialization;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import net.pilgrim.sgw.asn1.BerCodec;
import net.pilgrim.sgw.asn1.BerTlv;
import net.pilgrim.sgw.asn1.tcap.TcapBerCodec;
import net.pilgrim.sgw.model.TcapComponent;
import net.pilgrim.sgw.model.TcapMessage;
import net.pilgrim.sgw.model.TcapJsonCodec;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Strategy 1: Full JSON — pure text JSON TCAP envelope and JSON component parameters.
 * Strips binary BER fields ({@code berHex}, {@code berBase64}) on encode, decoding them into
 * structured {@code parameters} first if needed.
 */
@Singleton
public class FullJsonTcapSerializer implements TcapSerializer {

    public static final String CONTENT_TYPE = "application/json";
    private static final Set<String> SUPPORTED = Set.of(
            "application/json",
            "application/tcap+json"
    );

    private final TcapJsonCodec jsonCodec;

    public FullJsonTcapSerializer() {
        this(new TcapJsonCodec());
    }

    @Inject
    public FullJsonTcapSerializer(TcapJsonCodec jsonCodec) {
        this.jsonCodec = jsonCodec != null ? jsonCodec : new TcapJsonCodec();
    }

    @Override
    public TcapSerializationFormat format() {
        return TcapSerializationFormat.FULL_JSON;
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
        TcapMessage clean = toPureJsonCopy(message);
        return jsonCodec.encode(clean).getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public TcapMessage decode(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("Empty TCAP JSON payload");
        }
        return jsonCodec.decode(new String(payload, StandardCharsets.UTF_8));
    }

    private static TcapMessage toPureJsonCopy(TcapMessage src) {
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

                Map<String, Object> params = c.getParameters();
                if ((params == null || params.isEmpty()) && (hasText(c.getBerBase64()) || hasText(c.getBerHex()))) {
                    byte[] rawBer = hasText(c.getBerBase64())
                            ? Base64.getDecoder().decode(c.getBerBase64().trim())
                            : BerTlv.hexToBytes(c.getBerHex().trim());
                    BerTlv paramTlv = BerCodec.decode(rawBer);
                    params = TcapBerCodec.decodeParameters(c.getOperation(), paramTlv);
                }
                cc.setParameters(params != null ? new LinkedHashMap<>(params) : new LinkedHashMap<>());
                // Pure JSON: never emit binary BER fields
                cc.setBerHex(null);
                cc.setBerBase64(null);
                comps.add(cc);
            }
            copy.setComponents(comps);
        }
        return copy;
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }
}
