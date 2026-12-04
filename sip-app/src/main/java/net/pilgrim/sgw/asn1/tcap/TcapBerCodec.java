package net.pilgrim.sgw.asn1.tcap;

import net.pilgrim.sgw.asn1.BerCodec;
import net.pilgrim.sgw.asn1.BerTag;
import net.pilgrim.sgw.asn1.BerTlv;
import net.pilgrim.sgw.asn1.inap.InapCamelCodec;
import net.pilgrim.sgw.model.*;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * ITU-T Q.773 TCAP (Transaction Capabilities Application Part) ASN.1 BER Codec.
 * Bridges TcapMessage objects and standard binary TCAP envelopes.
 */
public final class TcapBerCodec {

    // ITU-T Q.773 Package Tags (Application Class)
    public static final int TAG_TC_UNI = 1;        // [APPLICATION 1] 0x61
    public static final int TAG_TC_BEGIN = 2;      // [APPLICATION 2] 0x62
    public static final int TAG_TC_END = 4;        // [APPLICATION 4] 0x64
    public static final int TAG_TC_CONTINUE = 5;   // [APPLICATION 5] 0x65
    public static final int TAG_TC_ABORT = 7;      // [APPLICATION 7] 0x67

    // Transaction ID Tags (Application Class, Primitive)
    public static final int TAG_OTID = 8;          // [APPLICATION 8] 0x48
    public static final int TAG_DTID = 9;          // [APPLICATION 9] 0x49

    // Dialogue & Component Portion Tags
    public static final int TAG_DIALOGUE_PORTION = 11; // [APPLICATION 11] 0x6B
    public static final int TAG_COMPONENT_PORTION = 12; // [APPLICATION 12] 0x6C

    // Component Tags (Context-Specific Class, Constructed)
    public static final int COMP_INVOKE = 1;              // [CONTEXT 1] 0xA1
    public static final int COMP_RETURN_RESULT_LAST = 2;  // [CONTEXT 2] 0xA2
    public static final int COMP_RETURN_ERROR = 3;        // [CONTEXT 3] 0xA3
    public static final int COMP_REJECT = 4;              // [CONTEXT 4] 0xA4
    public static final int COMP_RETURN_RESULT_NOT_LAST = 7; // [CONTEXT 7] 0xA7

    private TcapBerCodec() {}

    /**
     * Encodes a TcapMessage into ITU-T Q.773 ASN.1 BER bytes.
     */
    public static byte[] encode(TcapMessage message) {
        if (message == null) {
            throw new IllegalArgumentException("TcapMessage cannot be null");
        }

        List<BerTlv> children = new ArrayList<>();

        // 1. Transaction IDs
        if (message.getType() == TcapMessageType.TC_BEGIN || message.getType() == TcapMessageType.TC_CONTINUE) {
            if (message.getOtid() != null && !message.getOtid().isBlank()) {
                children.add(encodeTransactionId(TAG_OTID, message.getOtid()));
            }
        }

        if (message.getType() == TcapMessageType.TC_CONTINUE || message.getType() == TcapMessageType.TC_END || message.getType() == TcapMessageType.TC_ABORT) {
            if (message.getDtid() != null && !message.getDtid().isBlank()) {
                children.add(encodeTransactionId(TAG_DTID, message.getDtid()));
            }
        }

        // 2. Dialogue Portion (Optional)
        if (message.getDialogue() != null && message.getDialogue().getApplicationContext() != null) {
            children.add(encodeDialoguePortion(message.getDialogue().getApplicationContext()));
        }

        // 3. Component Portion
        if (message.getComponents() != null && !message.getComponents().isEmpty()) {
            List<BerTlv> compTlvs = new ArrayList<>();
            for (TcapComponent comp : message.getComponents()) {
                compTlvs.add(encodeComponent(comp));
            }
            children.add(new BerTlv(BerTag.application(TAG_COMPONENT_PORTION, true), compTlvs));
        }

        // 4. Wrap in Package Tag
        int packageTag;
        switch (message.getType()) {
            case TC_BEGIN -> packageTag = TAG_TC_BEGIN;
            case TC_CONTINUE -> packageTag = TAG_TC_CONTINUE;
            case TC_END -> packageTag = TAG_TC_END;
            case TC_ABORT -> packageTag = TAG_TC_ABORT;
            case TC_UNI -> packageTag = TAG_TC_UNI;
            default -> packageTag = TAG_TC_BEGIN;
        }

        BerTlv rootTlv = new BerTlv(BerTag.application(packageTag, true), children);
        return rootTlv.encode();
    }

    /**
     * Decodes ITU-T Q.773 ASN.1 BER bytes into a TcapMessage.
     */
    public static TcapMessage decode(byte[] data) {
        if (data == null || data.length == 0) {
            throw new IllegalArgumentException("Cannot decode empty TCAP data");
        }

        BerTlv root = BerCodec.decode(data);
        if (root.getTag().getTagClass() != BerTag.TagClass.APPLICATION) {
            throw new IllegalArgumentException("Expected APPLICATION class tag for TCAP, got: " + root.getTag().getTagClass());
        }

        TcapMessageType msgType;
        switch (root.getTag().getTagNumber()) {
            case TAG_TC_BEGIN -> msgType = TcapMessageType.TC_BEGIN;
            case TAG_TC_CONTINUE -> msgType = TcapMessageType.TC_CONTINUE;
            case TAG_TC_END -> msgType = TcapMessageType.TC_END;
            case TAG_TC_ABORT -> msgType = TcapMessageType.TC_ABORT;
            case TAG_TC_UNI -> msgType = TcapMessageType.TC_UNI;
            default -> throw new IllegalArgumentException("Unknown TCAP package tag: " + root.getTag().getTagNumber());
        }

        TcapMessage msg = new TcapMessage(msgType);

        for (BerTlv child : root.getChildren()) {
            if (child.getTag().getTagClass() == BerTag.TagClass.APPLICATION) {
                switch (child.getTag().getTagNumber()) {
                    case TAG_OTID -> msg.setOtid(decodeTransactionId(child));
                    case TAG_DTID -> msg.setDtid(decodeTransactionId(child));
                    case TAG_DIALOGUE_PORTION -> {
                        String appCtx = decodeDialoguePortion(child);
                        if (appCtx != null) {
                            msg.setDialogue(new TcapDialoguePortion(appCtx));
                        }
                    }
                    case TAG_COMPONENT_PORTION -> {
                        List<TcapComponent> components = new ArrayList<>();
                        for (BerTlv compTlv : child.getChildren()) {
                            components.add(decodeComponent(compTlv));
                        }
                        msg.setComponents(components);
                    }
                }
            }
        }

        return msg;
    }

    private static BerTlv encodeTransactionId(int tagNumber, String txId) {
        byte[] bytes;
        if (txId.matches("^[0-9a-fA-F]+$") && txId.length() % 2 == 0 && txId.length() <= 8) {
            bytes = BerTlv.hexToBytes(txId);
        } else {
            byte[] raw = txId.getBytes(StandardCharsets.UTF_8);
            if (raw.length > 4) {
                // ITU-T Q.773 specifies 1..4 octets for transaction IDs; hash into 4 bytes if longer
                int hash = txId.hashCode();
                bytes = new byte[]{
                        (byte) ((hash >> 24) & 0xFF),
                        (byte) ((hash >> 16) & 0xFF),
                        (byte) ((hash >> 8) & 0xFF),
                        (byte) (hash & 0xFF)
                };
            } else {
                bytes = raw;
            }
        }
        return new BerTlv(BerTag.application(tagNumber, false), bytes);
    }

    private static String decodeTransactionId(BerTlv tlv) {
        byte[] bytes = tlv.getValueBytes();
        return BerTlv.bytesToHex(bytes);
    }

    private static BerTlv encodeDialoguePortion(String appCtx) {
        // EXTERNAL [UNIVERSAL 8] SEQUENCE: single-ASN1-type [0] -> AARQ/AARE with ApplicationContextName
        BerTlv appCtxTlv = BerCodec.contextOctetString(1, appCtx.getBytes(StandardCharsets.UTF_8));
        BerTlv dialogueSeq = BerCodec.sequence(appCtxTlv);
        return new BerTlv(BerTag.application(TAG_DIALOGUE_PORTION, true), List.of(dialogueSeq));
    }

    private static String decodeDialoguePortion(BerTlv tlv) {
        for (BerTlv child : tlv.getChildren()) {
            for (BerTlv inner : child.getChildren()) {
                if (inner.getValueBytes().length > 0) {
                    return new String(inner.getValueBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        return null;
    }

    private static BerTlv encodeComponent(TcapComponent comp) {
        int compTag;
        TcapComponentType type = comp.getType() != null ? comp.getType() : TcapComponentType.INVOKE;
        switch (type) {
            case INVOKE -> compTag = COMP_INVOKE;
            case RETURN_RESULT_LAST -> compTag = COMP_RETURN_RESULT_LAST;
            case RETURN_RESULT_NOT_LAST -> compTag = COMP_RETURN_RESULT_NOT_LAST;
            case RETURN_ERROR -> compTag = COMP_RETURN_ERROR;
            case REJECT -> compTag = COMP_REJECT;
            default -> compTag = COMP_INVOKE;
        }

        List<BerTlv> fields = new ArrayList<>();
        int invokeId = comp.getInvokeId() != null ? comp.getInvokeId() : 1;
        fields.add(BerCodec.integer(invokeId));

        if (compTag == COMP_INVOKE) {
            // Operation code
            int opcode = parseOpcode(comp.getOperation());
            fields.add(BerCodec.integer(opcode));

            // Parameters
            if (comp.getBerBase64() != null && !comp.getBerBase64().isBlank()) {
                fields.add(BerCodec.decode(Base64.getDecoder().decode(comp.getBerBase64().trim())));
            } else if (comp.getBerHex() != null && !comp.getBerHex().isBlank()) {
                fields.add(BerCodec.decodeHex(comp.getBerHex()));
            } else if (comp.getParameters() != null && !comp.getParameters().isEmpty()) {
                fields.add(encodeParametersFromMap(opcode, comp.getParameters()));
            }
        } else if (compTag == COMP_RETURN_RESULT_LAST || compTag == COMP_RETURN_RESULT_NOT_LAST) {
            if (comp.getOperation() != null) {
                int opcode = parseOpcode(comp.getOperation());
                List<BerTlv> resFields = new ArrayList<>();
                resFields.add(BerCodec.integer(opcode));
                if (comp.getBerBase64() != null && !comp.getBerBase64().isBlank()) {
                    resFields.add(BerCodec.decode(Base64.getDecoder().decode(comp.getBerBase64().trim())));
                } else if (comp.getBerHex() != null && !comp.getBerHex().isBlank()) {
                    resFields.add(BerCodec.decodeHex(comp.getBerHex()));
                } else if (comp.getParameters() != null && !comp.getParameters().isEmpty()) {
                    resFields.add(encodeParametersFromMap(opcode, comp.getParameters()));
                }
                fields.add(BerCodec.sequence(resFields.toArray(new BerTlv[0])));
            }
        } else if (compTag == COMP_RETURN_ERROR) {
            int errorCode = 1;
            try {
                if (comp.getErrorCode() != null) errorCode = Integer.parseInt(comp.getErrorCode());
            } catch (NumberFormatException ignored) {}
            fields.add(BerCodec.integer(errorCode));
        } else if (compTag == COMP_REJECT) {
            fields.add(BerCodec.contextInteger(0, 0)); // generalProblem: unrecognizedComponent
        }

        return new BerTlv(BerTag.contextSpecific(compTag, true), fields);
    }

    private static TcapComponent decodeComponent(BerTlv tlv) {
        TcapComponent comp = new TcapComponent();
        int compTag = tlv.getTag().getTagNumber();

        switch (compTag) {
            case COMP_INVOKE -> comp.setType(TcapComponentType.INVOKE);
            case COMP_RETURN_RESULT_LAST -> comp.setType(TcapComponentType.RETURN_RESULT_LAST);
            case COMP_RETURN_RESULT_NOT_LAST -> comp.setType(TcapComponentType.RETURN_RESULT_NOT_LAST);
            case COMP_RETURN_ERROR -> comp.setType(TcapComponentType.RETURN_ERROR);
            case COMP_REJECT -> comp.setType(TcapComponentType.REJECT);
            default -> comp.setType(TcapComponentType.INVOKE);
        }

        List<BerTlv> children = tlv.getChildren();
        if (!children.isEmpty()) {
            comp.setInvokeId(children.get(0).asInteger());
        }

        if (comp.getType() == TcapComponentType.INVOKE && children.size() >= 2) {
            int opcode = children.get(1).asInteger();
            comp.setOperation(opcodeToName(opcode));
            if (children.size() >= 3) {
                BerTlv paramTlv = children.get(2);
                comp.setBerHex(paramTlv.toHex());
                comp.setParameters(decodeParameters(comp.getOperation(), paramTlv));
            }
        } else if ((comp.getType() == TcapComponentType.RETURN_RESULT_LAST || comp.getType() == TcapComponentType.RETURN_RESULT_NOT_LAST)
                && children.size() >= 2) {
            BerTlv resultSeq = children.get(1);
            if (resultSeq.isConstructed() && !resultSeq.getChildren().isEmpty()) {
                int opcode = resultSeq.getChildren().get(0).asInteger();
                comp.setOperation(opcodeToName(opcode));
                if (resultSeq.getChildren().size() >= 2) {
                    BerTlv paramTlv = resultSeq.getChildren().get(1);
                    comp.setBerHex(paramTlv.toHex());
                    comp.setParameters(decodeParameters(comp.getOperation(), paramTlv));
                }
            }
        }

        return comp;
    }

    private static int parseOpcode(String operation) {
        if (operation == null) return 0;
        return switch (operation.toLowerCase(Locale.ROOT)) {
            case "initialdp", "idp" -> InapCamelCodec.OP_INITIAL_DP;
            case "connect" -> InapCamelCodec.OP_CONNECT;
            case "releasecall" -> InapCamelCodec.OP_RELEASE_CALL;
            case "requestreportbcsmevent" -> InapCamelCodec.OP_REQUEST_REPORT_BCSM;
            case "eventreportbcsm" -> InapCamelCodec.OP_EVENT_REPORT_BCSM;
            case "continue" -> InapCamelCodec.OP_CONTINUE;
            case "furnishcharginginformation" -> InapCamelCodec.OP_FURNISH_CHARGING_INFO;
            case "applycharging" -> InapCamelCodec.OP_APPLY_CHARGING;
            case "applychargingreport" -> InapCamelCodec.OP_APPLY_CHARGING_REPORT;
            case "playannouncement" -> InapCamelCodec.OP_PLAY_ANNOUNCEMENT;
            case "promptandcollectuserinformation", "playandcollectuserinfo" -> InapCamelCodec.OP_PROMPT_AND_COLLECT_USER_INFORMATION;
            case "specializedresourcereport" -> InapCamelCodec.OP_SPECIALIZED_RESOURCE_REPORT;
            default -> {
                try {
                    yield Integer.parseInt(operation);
                } catch (NumberFormatException e) {
                    yield 0;
                }
            }
        };
    }

    private static String opcodeToName(int opcode) {
        return switch (opcode) {
            case InapCamelCodec.OP_INITIAL_DP -> "initialDP";
            case InapCamelCodec.OP_CONNECT -> "connect";
            case InapCamelCodec.OP_RELEASE_CALL -> "releaseCall";
            case InapCamelCodec.OP_REQUEST_REPORT_BCSM -> "requestReportBCSMEvent";
            case InapCamelCodec.OP_EVENT_REPORT_BCSM -> "eventReportBCSM";
            case InapCamelCodec.OP_CONTINUE -> "continue";
            case InapCamelCodec.OP_FURNISH_CHARGING_INFO -> "furnishChargingInformation";
            case InapCamelCodec.OP_APPLY_CHARGING -> "applyCharging";
            case InapCamelCodec.OP_APPLY_CHARGING_REPORT -> "applyChargingReport";
            case InapCamelCodec.OP_PLAY_ANNOUNCEMENT -> "playAnnouncement";
            case InapCamelCodec.OP_PROMPT_AND_COLLECT_USER_INFORMATION -> "playAndCollectUserInfo";
            case InapCamelCodec.OP_SPECIALIZED_RESOURCE_REPORT -> "specializedResourceReport";
            default -> "opcode_" + opcode;
        };
    }

    /**
     * Encodes structured INAP/CAMEL component parameters into an ASN.1 BER TLV for the given operation.
     */
    public static BerTlv encodeParameters(String operation, Map<String, Object> params) {
        return encodeParametersFromMap(parseOpcode(operation), params != null ? params : Collections.emptyMap());
    }

    /**
     * Decodes an ASN.1 BER parameter TLV into a semantic parameter map for known INAP/CAMEL operations,
     * falling back to raw tag-indexed TLV decoding.
     */
    public static Map<String, Object> decodeParameters(String operation, BerTlv paramTlv) {
        if (paramTlv == null) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> map = new LinkedHashMap<>(paramTlv.toMap());
        int opcode = parseOpcode(operation);
        try {
            if (opcode == InapCamelCodec.OP_INITIAL_DP) {
                InapCamelCodec.InitialDPData idp = InapCamelCodec.decodeInitialDP(paramTlv);
                map.put("serviceKey", idp.serviceKey());
                if (idp.calledPartyNumber() != null) map.put("calledPartyNumber", idp.calledPartyNumber());
                if (idp.callingPartyNumber() != null) map.put("callingPartyNumber", idp.callingPartyNumber());
            } else if (opcode == InapCamelCodec.OP_CONNECT) {
                String dest = InapCamelCodec.decodeConnect(paramTlv);
                if (dest != null) map.put("destinationRoutingAddress", dest);
            } else if (opcode == InapCamelCodec.OP_APPLY_CHARGING) {
                map.put("maxCallPeriodDuration", InapCamelCodec.decodeApplyCharging(paramTlv));
            } else if (opcode == InapCamelCodec.OP_PLAY_ANNOUNCEMENT) {
                InapCamelCodec.PlayAnnouncementData pa = InapCamelCodec.decodePlayAnnouncement(paramTlv);
                map.put("messageId", pa.messageId());
                map.put("numberOfRepetitions", pa.numberOfLoops());
                map.put("requestAnnouncementCompleteNotification", pa.requestAnnouncementComplete());
            } else if (opcode == InapCamelCodec.OP_PROMPT_AND_COLLECT_USER_INFORMATION) {
                InapCamelCodec.PromptAndCollectData pc = InapCamelCodec.decodePromptAndCollectUserInfo(paramTlv);
                map.put("messageId", pc.messageId());
                map.put("minDigits", pc.minDigits());
                map.put("maxDigits", pc.maxDigits());
                if (pc.endOfReplyDigit() != null) map.put("endOfReplyDigit", pc.endOfReplyDigit());
            }
        } catch (Exception ignored) {
            // Keep raw BER tag map fallback
        }
        return map;
    }

    private static BerTlv encodeParametersFromMap(int opcode, Map<String, Object> params) {
        if (opcode == InapCamelCodec.OP_INITIAL_DP) {
            int serviceKey = params.get("serviceKey") instanceof Number n ? n.intValue() : 1;
            String called = Objects.toString(params.get("calledPartyNumber"), "1234");
            String calling = Objects.toString(params.get("callingPartyNumber"), "5678");
            return InapCamelCodec.encodeInitialDP(serviceKey, called, calling);
        } else if (opcode == InapCamelCodec.OP_CONNECT) {
            String dest = Objects.toString(params.get("destinationRoutingAddress"), "1234");
            return InapCamelCodec.encodeConnect(dest);
        } else if (opcode == InapCamelCodec.OP_RELEASE_CALL) {
            int cause = params.get("cause") instanceof Number n ? n.intValue() : 31;
            return InapCamelCodec.encodeReleaseCall(cause);
        } else if (opcode == InapCamelCodec.OP_APPLY_CHARGING) {
            int maxDuration = params.get("maxCallPeriodDuration") instanceof Number n ? n.intValue() : 60;
            return InapCamelCodec.encodeApplyCharging(maxDuration);
        } else if (opcode == InapCamelCodec.OP_PLAY_ANNOUNCEMENT) {
            int msgId = params.get("messageId") instanceof Number n ? n.intValue() : 1;
            return InapCamelCodec.encodePlayAnnouncement(msgId, 1, true);
        } else if (opcode == InapCamelCodec.OP_PROMPT_AND_COLLECT_USER_INFORMATION) {
            int msgId = params.get("messageId") instanceof Number n ? n.intValue() : 1;
            int minDigits = params.get("minDigits") instanceof Number n ? n.intValue() : 1;
            int maxDigits = params.get("maxDigits") instanceof Number n ? n.intValue() : 4;
            String endDigit = Objects.toString(params.get("endOfReplyDigit"), "#");
            return InapCamelCodec.encodePromptAndCollectUserInfo(msgId, minDigits, maxDigits, endDigit);
        }
        return BerCodec.sequence();
    }
}
