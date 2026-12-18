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

    // Dialogue, Abort & Component Portion Tags
    public static final int TAG_P_ABORT_CAUSE = 10;     // [APPLICATION 10] 0x4A
    public static final int TAG_DIALOGUE_PORTION = 11;  // [APPLICATION 11] 0x6B
    public static final int TAG_COMPONENT_PORTION = 12; // [APPLICATION 12] 0x6C

    // Dialogue PDU Tags (ITU-T Q.773)
    private static final BerTag TAG_EXTERNAL = BerTag.universal(8, true);        // 0x28
    private static final int DIALOGUE_AARQ = 0;                                   // [APPLICATION 0] 0x60
    private static final int DIALOGUE_AARE = 1;                                   // [APPLICATION 1] 0x61
    private static final int DIALOGUE_ABRT = 4;                                   // [APPLICATION 4] 0x64
    // ITU-T Q.773 dialogue-as-id OID: 0.0.17.773.1.1.1
    private static final byte[] DIALOGUE_AS_ID_OID = new byte[]{0x00, 0x11, (byte) 0x86, 0x05, 0x01, 0x01, 0x01};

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

        // 2. Abort Cause or Dialogue Portion (Optional)
        if (message.getType() == TcapMessageType.TC_ABORT) {
            if ("provider".equalsIgnoreCase(message.getAbortSource())) {
                int pCause = encodePAbortCause(message.getAbortReason());
                children.add(BerCodec.integer(BerTag.application(TAG_P_ABORT_CAUSE, false), pCause));
            } else if (message.getAbortReason() != null && !message.getAbortReason().isBlank()) {
                children.add(encodeUserAbortDialogue(message.getAbortReason()));
            }
        } else if (message.getDialogue() != null && message.getDialogue().getApplicationContext() != null) {
            boolean isResponse = (message.getType() == TcapMessageType.TC_CONTINUE || message.getType() == TcapMessageType.TC_END);
            children.add(encodeDialoguePortion(message.getDialogue().getApplicationContext(), isResponse));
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
                    case TAG_P_ABORT_CAUSE -> {
                        msg.setAbortSource("provider");
                        msg.setAbortReason(decodePAbortCause(child.asInteger()));
                    }
                    case TAG_DIALOGUE_PORTION -> {
                        if (msgType == TcapMessageType.TC_ABORT) {
                            String abortReason = decodeUserAbortDialogue(child);
                            if (abortReason != null) {
                                msg.setAbortSource("user");
                                msg.setAbortReason(abortReason);
                            }
                        } else {
                            String appCtx = decodeDialoguePortion(child);
                            if (appCtx != null) {
                                msg.setDialogue(new TcapDialoguePortion(appCtx));
                            }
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

    private static BerTlv encodeDialoguePortion(String appCtx, boolean isResponse) {
        // ITU-T Q.773: DialoguePortion [APPLICATION 11] -> EXTERNAL [UNIVERSAL 8] {
        //   direct-reference OID (0.0.17.773.1.1.1),
        //   encoding [0] single-ASN1-type { AARQ [APPLICATION 0] / AARE [APPLICATION 1] {
        //     application-context-name [1] { OID or UTF8 } } } }
        BerTlv oidOrStr = isDottedOid(appCtx)
                ? new BerTlv(BerTag.OID, encodeOid(appCtx))
                : new BerTlv(BerTag.UTF8_STRING, appCtx.getBytes(StandardCharsets.UTF_8));
        BerTlv appCtxContainer = BerCodec.contextConstructed(1, oidOrStr);
        List<BerTlv> pduChildren = new ArrayList<>();
        pduChildren.add(appCtxContainer);
        if (isResponse) {
            // AARE result [2] = accepted (0)
            pduChildren.add(BerCodec.contextConstructed(2, BerCodec.integer(0)));
        }
        BerTlv dialoguePdu = new BerTlv(BerTag.application(isResponse ? DIALOGUE_AARE : DIALOGUE_AARQ, true), pduChildren);
        BerTlv singleAsn1 = BerCodec.contextConstructed(0, dialoguePdu);
        BerTlv directRef = new BerTlv(BerTag.OID, DIALOGUE_AS_ID_OID);
        BerTlv external = new BerTlv(TAG_EXTERNAL, List.of(directRef, singleAsn1));
        return new BerTlv(BerTag.application(TAG_DIALOGUE_PORTION, true), List.of(external));
    }

    private static String decodeDialoguePortion(BerTlv tlv) {
        for (BerTlv child : tlv.getChildren()) {
            // Standard ITU-T Q.773 EXTERNAL [UNIVERSAL 8] -> [0] single-ASN1-type -> AARQ/AARE -> [1] appCtx
            if (child.getTag().getTagClass() == BerTag.TagClass.UNIVERSAL && child.getTag().getTagNumber() == 8) {
                Optional<BerTlv> singleAsn1 = child.findChild(0);
                if (singleAsn1.isPresent() && !singleAsn1.get().getChildren().isEmpty()) {
                    BerTlv pdu = singleAsn1.get().getChildren().get(0);
                    Optional<BerTlv> acn = pdu.findChild(1);
                    if (acn.isPresent()) {
                        return extractAppContextValue(acn.get());
                    }
                }
            }
            // Legacy fallback: SEQUENCE -> [1] OCTET STRING
            for (BerTlv inner : child.getChildren()) {
                if (inner.getValueBytes().length > 0) {
                    return new String(inner.getValueBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        return null;
    }

    private static String extractAppContextValue(BerTlv acnTlv) {
        if (acnTlv.isConstructed() && !acnTlv.getChildren().isEmpty()) {
            BerTlv inner = acnTlv.getChildren().get(0);
            if (inner.getTag().getTagClass() == BerTag.TagClass.UNIVERSAL && inner.getTag().getTagNumber() == 6) {
                return decodeOid(inner.getValueBytes());
            }
            if (inner.getValueBytes().length > 0) {
                return new String(inner.getValueBytes(), StandardCharsets.UTF_8);
            }
        } else if (acnTlv.getValueBytes().length > 0) {
            return new String(acnTlv.getValueBytes(), StandardCharsets.UTF_8);
        }
        return null;
    }

    private static BerTlv encodeUserAbortDialogue(String reason) {
        BerTlv abortSource = BerCodec.contextInteger(0, 0); // dialogue-service-user (0)
        BerTlv userInfo = BerCodec.contextOctetString(30, reason.getBytes(StandardCharsets.UTF_8));
        BerTlv abrtPdu = new BerTlv(BerTag.application(DIALOGUE_ABRT, true), List.of(abortSource, userInfo));
        BerTlv singleAsn1 = BerCodec.contextConstructed(0, abrtPdu);
        BerTlv directRef = new BerTlv(BerTag.OID, DIALOGUE_AS_ID_OID);
        BerTlv external = new BerTlv(TAG_EXTERNAL, List.of(directRef, singleAsn1));
        return new BerTlv(BerTag.application(TAG_DIALOGUE_PORTION, true), List.of(external));
    }

    private static String decodeUserAbortDialogue(BerTlv tlv) {
        for (BerTlv child : tlv.getChildren()) {
            if (child.getTag().getTagClass() == BerTag.TagClass.UNIVERSAL && child.getTag().getTagNumber() == 8) {
                Optional<BerTlv> singleAsn1 = child.findChild(0);
                if (singleAsn1.isPresent() && !singleAsn1.get().getChildren().isEmpty()) {
                    BerTlv abrt = singleAsn1.get().getChildren().get(0);
                    Optional<BerTlv> userInfo = abrt.findChild(30);
                    if (userInfo.isPresent() && userInfo.get().getValueBytes().length > 0) {
                        return new String(userInfo.get().getValueBytes(), StandardCharsets.UTF_8);
                    }
                    Optional<BerTlv> src = abrt.findChild(0);
                    if (src.isPresent()) {
                        return src.get().asInteger() == 1 ? "dialogue-service-provider" : "dialogue-service-user";
                    }
                }
            }
        }
        return "userAbort";
    }

    private static int encodePAbortCause(String reason) {
        if (reason == null) return 0;
        return switch (reason.toLowerCase(Locale.ROOT)) {
            case "unrecognizedmessagetype" -> 0;
            case "unrecognizedtxid", "unrecognizedtransactionid" -> 1;
            case "badlyformattedtransactionportion" -> 2;
            case "incorrecttransactionportion" -> 3;
            case "resourcelimitation" -> 4;
            default -> {
                try {
                    yield Integer.parseInt(reason);
                } catch (NumberFormatException e) {
                    yield 1;
                }
            }
        };
    }

    private static String decodePAbortCause(int code) {
        return switch (code) {
            case 0 -> "unrecognizedMessageType";
            case 1 -> "unrecognizedTxId";
            case 2 -> "badlyFormattedTransactionPortion";
            case 3 -> "incorrectTransactionPortion";
            case 4 -> "resourceLimitation";
            default -> "pAbortCause_" + code;
        };
    }

    private static boolean isDottedOid(String s) {
        return s != null && s.matches("^[0-2]\\.\\d+(\\.\\d+)+$");
    }

    static byte[] encodeOid(String oid) {
        String[] parts = oid.split("\\.");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int first = Integer.parseInt(parts[0]);
        int second = Integer.parseInt(parts[1]);
        out.write(first * 40 + second);
        for (int i = 2; i < parts.length; i++) {
            long val = Long.parseLong(parts[i]);
            if (val < 128) {
                out.write((int) val);
            } else {
                byte[] buf = new byte[10];
                int idx = 0;
                buf[idx++] = (byte) (val & 0x7F);
                val >>>= 7;
                while (val > 0) {
                    buf[idx++] = (byte) ((val & 0x7F) | 0x80);
                    val >>>= 7;
                }
                for (int j = idx - 1; j >= 0; j--) {
                    out.write(buf[j]);
                }
            }
        }
        return out.toByteArray();
    }

    static String decodeOid(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return "";
        StringBuilder sb = new StringBuilder();
        int first = bytes[0] & 0xFF;
        int arc0 = Math.min(2, first / 40);
        int arc1 = first - arc0 * 40;
        sb.append(arc0).append('.').append(arc1);
        long value = 0;
        for (int i = 1; i < bytes.length; i++) {
            int b = bytes[i] & 0xFF;
            value = (value << 7) | (b & 0x7F);
            if ((b & 0x80) == 0) {
                sb.append('.').append(value);
                value = 0;
            }
        }
        return sb.toString();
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
        } else if (comp.getType() == TcapComponentType.RETURN_ERROR && children.size() >= 2) {
            int errorCode = children.get(1).asInteger();
            comp.setErrorCode(String.valueOf(errorCode));
            if (children.size() >= 3) {
                BerTlv paramTlv = children.get(2);
                comp.setBerHex(paramTlv.toHex());
                comp.setParameters(new LinkedHashMap<>(paramTlv.toMap()));
            }
        } else if (comp.getType() == TcapComponentType.REJECT && children.size() >= 2) {
            BerTlv problemTlv = children.get(1);
            int problemTag = problemTlv.getTag().getTagNumber();
            int problemCode = problemTlv.asInteger();
            String problemClass = switch (problemTag) {
                case 0 -> "generalProblem";
                case 1 -> "invokeProblem";
                case 2 -> "returnResultProblem";
                case 3 -> "returnErrorProblem";
                default -> "problem_" + problemTag;
            };
            comp.setErrorCode(problemClass + ":" + problemCode);
            comp.setParameters(Map.of("problemClass", problemClass, "problemCode", problemCode));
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
                if (pa.announcementText() != null) map.put("announcementText", pa.announcementText());
                map.put("numberOfLoops", pa.numberOfLoops());
                map.put("numberOfRepetitions", pa.numberOfLoops());
                if (pa.duration() > 0) map.put("duration", pa.duration());
                map.put("disconnectFromIpForbidden", pa.disconnectFromIpForbidden());
                map.put("requestAnnouncementComplete", pa.requestAnnouncementComplete());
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
            int serviceKey = intParam(params, "serviceKey", 1);
            String called = Objects.toString(params.get("calledPartyNumber"), "1234");
            String calling = Objects.toString(params.get("callingPartyNumber"), "5678");
            return InapCamelCodec.encodeInitialDP(serviceKey, called, calling);
        } else if (opcode == InapCamelCodec.OP_CONNECT) {
            String dest = Objects.toString(params.get("destinationRoutingAddress"), "1234");
            return InapCamelCodec.encodeConnect(dest);
        } else if (opcode == InapCamelCodec.OP_RELEASE_CALL) {
            int cause = intParam(params, "cause", 31);
            return InapCamelCodec.encodeReleaseCall(cause);
        } else if (opcode == InapCamelCodec.OP_APPLY_CHARGING) {
            int maxDuration = intParam(params, "maxCallPeriodDuration", 60);
            return InapCamelCodec.encodeApplyCharging(maxDuration);
        } else if (opcode == InapCamelCodec.OP_PLAY_ANNOUNCEMENT) {
            Integer msgId = params.containsKey("messageId") ? intParam(params, "messageId", 1) : 1;
            String text = params.get("announcementText") != null ? String.valueOf(params.get("announcementText")) : null;
            int loops = params.containsKey("numberOfLoops")
                    ? intParam(params, "numberOfLoops", 1)
                    : intParam(params, "numberOfRepetitions", 1);
            Integer duration = params.containsKey("duration") ? intParam(params, "duration", 0) : null;
            boolean disconnectForbidden = boolParam(params, "disconnectFromIpForbidden", true);
            boolean requestComplete = params.containsKey("requestAnnouncementComplete")
                    ? boolParam(params, "requestAnnouncementComplete", true)
                    : boolParam(params, "requestAnnouncementCompleteNotification", true);
            return InapCamelCodec.encodePlayAnnouncement(msgId, text, loops, duration, disconnectForbidden, requestComplete);
        } else if (opcode == InapCamelCodec.OP_PROMPT_AND_COLLECT_USER_INFORMATION) {
            int msgId = intParam(params, "messageId", 1);
            int minDigits = intParam(params, "minDigits", 1);
            int maxDigits = intParam(params, "maxDigits", 4);
            String endDigit = Objects.toString(params.get("endOfReplyDigit"), "#");
            return InapCamelCodec.encodePromptAndCollectUserInfo(msgId, minDigits, maxDigits, endDigit);
        }
        return BerCodec.sequence();
    }

    private static int intParam(Map<String, Object> params, String key, int defaultValue) {
        Object val = params.get(key);
        if (val instanceof Number n) return n.intValue();
        if (val instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {}
        }
        return defaultValue;
    }

    private static boolean boolParam(Map<String, Object> params, String key, boolean defaultValue) {
        Object val = params.get(key);
        if (val instanceof Boolean b) return b;
        if (val instanceof String s && !s.isBlank()) {
            return Boolean.parseBoolean(s.trim());
        }
        return defaultValue;
    }
}
