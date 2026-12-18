package net.pilgrim.sigtransim;

import net.pilgrim.sgw.asn1.tcap.TcapBerCodec;
import net.pilgrim.sgw.m3ua.M3uaMessage;
import net.pilgrim.sgw.m3ua.sccp.SccpCodec;
import net.pilgrim.sgw.m3ua.sccp.SccpMessage;
import net.pilgrim.sgw.model.TcapComponent;
import net.pilgrim.sgw.model.TcapComponentType;
import net.pilgrim.sgw.model.TcapDialoguePortion;
import net.pilgrim.sgw.model.TcapMessage;
import net.pilgrim.sgw.model.TcapMessageType;
import net.pilgrim.sigtransim.SigtranScenario.ComponentSpec;
import net.pilgrim.sigtransim.SigtranScenario.FrameSpec;
import net.pilgrim.sigtransim.SigtranScenario.M3uaConfig;
import net.pilgrim.sigtransim.SigtranScenario.M3uaType;
import net.pilgrim.sigtransim.SigtranScenario.TcapSpec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure M3UA/SCCP/TCAP frame builder, decoder, field extractor, and expectation matcher for {@link ScenarioRunner}.
 */
final class FrameCodec {

    private static final Pattern VAR_PATTERN = Pattern.compile("\\$\\{([^}]+)}");

    private FrameCodec() {}

    record DecodedFrame(
            M3uaMessage raw,
            M3uaType m3uaType,
            String m3uaTypeLabel,
            int opc,
            int dpc,
            int si,
            int ni,
            SccpMessage sccp,
            TcapMessage tcap
    ) {
        String dtidKey() {
            return tcap != null && tcap.getDtid() != null && !tcap.getDtid().isBlank()
                    ? tcap.getDtid().toLowerCase()
                    : null;
        }
    }

    record OutboundFrame(M3uaMessage message, String otidKey) {}

    static OutboundFrame buildOutbound(M3uaConfig cfg, FrameSpec spec, Map<String, String> vars) {
        return switch (spec.m3ua()) {
            case ASPUP -> new OutboundFrame(M3uaMessage.aspUp(), null);
            case ASPUP_ACK -> new OutboundFrame(M3uaMessage.aspUpAck(), null);
            case ASPDN -> new OutboundFrame(M3uaMessage.aspDown(), null);
            case ASPDN_ACK -> new OutboundFrame(M3uaMessage.aspDownAck(), null);
            case ASPAC -> new OutboundFrame(M3uaMessage.aspActive(spec.trafficMode() != null ? spec.trafficMode() : 1), null);
            case ASPAC_ACK -> new OutboundFrame(M3uaMessage.aspActiveAck(), null);
            case ASPIA -> new OutboundFrame(M3uaMessage.aspInactive(), null);
            case ASPIA_ACK -> new OutboundFrame(M3uaMessage.aspInactiveAck(), null);
            case BEAT -> new OutboundFrame(M3uaMessage.beat(), null);
            case BEAT_ACK -> new OutboundFrame(M3uaMessage.beatAck(), null);
            case NTFY -> new OutboundFrame(M3uaMessage.notify(1, 3), null); // AS-State_Change: AS-Active
            case DATA -> {
                TcapMessage tcap = buildTcap(spec.tcap(), vars);
                byte[] tcapBytes = TcapBerCodec.encode(tcap);
                SccpMessage sccp = SccpMessage.udt(cfg.callingSsn(), cfg.calledSsn(), tcapBytes);
                M3uaMessage m3ua = M3uaMessage.data(cfg.opc(), cfg.dpc(), cfg.si(), cfg.ni(), cfg.mp(), cfg.sls(), SccpCodec.encode(sccp));
                String otidKey = tcap.getOtid() != null && !tcap.getOtid().isBlank()
                        ? tcap.getOtid().toLowerCase()
                        : null;
                yield new OutboundFrame(m3ua, otidKey);
            }
            default -> throw new IllegalArgumentException("Unsupported outbound M3UA type: " + spec.m3ua());
        };
    }

    private static TcapMessage buildTcap(TcapSpec spec, Map<String, String> vars) {
        TcapMessage msg = new TcapMessage(spec.type());
        if (spec.otid() != null) msg.setOtid(interpolate(spec.otid(), vars));
        if (spec.dtid() != null) msg.setDtid(interpolate(spec.dtid(), vars));
        if (spec.applicationContext() != null) {
            msg.setDialogue(new TcapDialoguePortion(interpolate(spec.applicationContext(), vars)));
        }
        if (spec.abortReason() != null) msg.setAbortReason(interpolate(spec.abortReason(), vars));
        if (spec.abortSource() != null) msg.setAbortSource(interpolate(spec.abortSource(), vars));

        List<TcapComponent> comps = new ArrayList<>(spec.components().size());
        for (ComponentSpec cs : spec.components()) {
            int invokeId = Integer.parseInt(interpolate(cs.invokeId(), vars));
            String op = cs.operation() != null ? interpolate(cs.operation(), vars) : null;
            Map<String, Object> resolvedParams = new LinkedHashMap<>();
            for (Map.Entry<String, Object> pe : cs.params().entrySet()) {
                Object val = pe.getValue();
                resolvedParams.put(pe.getKey(), val instanceof String s ? interpolate(s, vars) : val);
            }
            TcapComponent comp;
            if (cs.type() == TcapComponentType.RETURN_ERROR) {
                String errCode = cs.errorCode() != null ? interpolate(cs.errorCode(), vars) : "0";
                comp = TcapComponent.returnError(invokeId, errCode, resolvedParams);
            } else {
                comp = new TcapComponent(cs.type(), invokeId, op, resolvedParams);
            }
            if (cs.berHex() != null) comp.setBerHex(interpolate(cs.berHex(), vars));
            if (cs.berBase64() != null) comp.setBerBase64(interpolate(cs.berBase64(), vars));
            comps.add(comp);
        }
        msg.setComponents(comps);
        return msg;
    }

    static DecodedFrame decode(M3uaMessage msg) {
        M3uaType type = classifyM3ua(msg);
        String label = type != null ? type.name() : "CLASS_" + msg.getMessageClass() + "_TYPE_" + msg.getMessageType();
        if (type != M3uaType.DATA) {
            return new DecodedFrame(msg, type, label, 0, 0, 0, 0, null, null);
        }
        Optional<M3uaMessage.ProtocolData> pdOpt = msg.parseProtocolData();
        if (pdOpt.isEmpty()) {
            return new DecodedFrame(msg, type, label, 0, 0, 0, 0, null, null);
        }
        M3uaMessage.ProtocolData pd = pdOpt.get();
        SccpMessage sccp = SccpCodec.decode(pd.userData());
        TcapMessage tcap = sccp.getUserData() != null && sccp.getUserData().length > 0
                ? TcapBerCodec.decode(sccp.getUserData())
                : null;
        return new DecodedFrame(msg, type, label, pd.opc(), pd.dpc(), pd.si(), pd.ni(), sccp, tcap);
    }

    static void verifyAndStore(FrameSpec spec, DecodedFrame frame, Map<String, String> vars) {
        if (spec.m3ua() != frame.m3uaType()) {
            throw new IllegalStateException("Expected M3UA " + spec.m3ua() + ", got " + frame.m3uaTypeLabel());
        }
        if (spec.tcap() != null && spec.tcap().type() != null) {
            if (frame.tcap() == null) {
                throw new IllegalStateException("Expected TCAP " + spec.tcap().type() + ", but M3UA message had no TCAP payload");
            }
            TcapMessageType expectedTcap = spec.tcap().type();
            if (frame.tcap().getType() != expectedTcap) {
                throw new IllegalStateException("Expected TCAP " + expectedTcap + ", got " + frame.tcap().getType());
            }
        }
        for (Map.Entry<String, Object> exp : spec.expect().entrySet()) {
            String expectedVal = interpolate(String.valueOf(exp.getValue()), vars);
            String actualVal = extractField(frame, exp.getKey());
            if (actualVal == null || !valuesMatch(exp.getKey(), expectedVal, actualVal)) {
                throw new IllegalStateException("Expectation failed for '" + exp.getKey()
                        + "': expected='" + expectedVal + "', actual='" + actualVal + "'");
            }
        }
        for (Map.Entry<String, String> st : spec.store().entrySet()) {
            String val = extractField(frame, st.getValue());
            if (val == null) {
                throw new IllegalStateException("Store failed: field '" + st.getValue()
                        + "' not found in received " + frame.m3uaTypeLabel() + " frame");
            }
            vars.put(st.getKey(), val);
        }
    }

    static String extractField(DecodedFrame f, String path) {
        if (path == null) return null;
        return switch (path) {
            case "m3ua.type" -> f.m3uaTypeLabel();
            case "m3ua.opc" -> String.valueOf(f.opc());
            case "m3ua.dpc" -> String.valueOf(f.dpc());
            case "m3ua.si" -> String.valueOf(f.si());
            case "m3ua.ni" -> String.valueOf(f.ni());
            case "sccp.callingSsn" -> f.sccp() != null ? String.valueOf(f.sccp().getCallingSsn()) : null;
            case "sccp.calledSsn" -> f.sccp() != null ? String.valueOf(f.sccp().getCalledSsn()) : null;
            case "tcap.type" -> f.tcap() != null && f.tcap().getType() != null ? f.tcap().getType().name() : null;
            case "tcap.otid" -> f.tcap() != null ? f.tcap().getOtid() : null;
            case "tcap.dtid" -> f.tcap() != null ? f.tcap().getDtid() : null;
            case "tcap.applicationContext" -> f.tcap() != null && f.tcap().getDialogue() != null
                    ? f.tcap().getDialogue().getApplicationContext() : null;
            case "tcap.abortReason" -> f.tcap() != null ? f.tcap().getAbortReason() : null;
            case "tcap.abortSource" -> f.tcap() != null ? f.tcap().getAbortSource() : null;
            default -> extractComponentField(f, path);
        };
    }

    private static String extractComponentField(DecodedFrame f, String path) {
        if (!path.startsWith("component.") || f.tcap() == null || f.tcap().getComponents() == null) {
            return null;
        }
        String[] parts = path.split("\\.");
        if (parts.length < 3) return null;
        int idx;
        try {
            idx = Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            return null;
        }
        if (idx < 0 || idx >= f.tcap().getComponents().size()) return null;
        TcapComponent comp = f.tcap().getComponents().get(idx);
        return switch (parts[2]) {
            case "type" -> comp.getType() != null ? comp.getType().name() : null;
            case "invokeId" -> comp.getInvokeId() != null ? String.valueOf(comp.getInvokeId()) : null;
            case "operation" -> comp.getOperation();
            case "errorCode" -> comp.getErrorCode();
            case "berHex" -> comp.getBerHex();
            case "params" -> (parts.length >= 4 && comp.getParameters() != null
                    && comp.getParameters().get(parts[3]) != null)
                    ? String.valueOf(comp.getParameters().get(parts[3])) : null;
            default -> null;
        };
    }

    private static boolean valuesMatch(String path, String expected, String actual) {
        if ("tcap.otid".equals(path) || "tcap.dtid".equals(path) || "tcap.type".equals(path)
                || path.endsWith(".operation") || path.endsWith(".type") || path.endsWith(".berHex")) {
            return expected.equalsIgnoreCase(actual);
        }
        return expected.equals(actual);
    }

    static String interpolate(String template, Map<String, String> vars) {
        if (template == null || !template.contains("${")) return template;
        Matcher m = VAR_PATTERN.matcher(template);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String key = m.group(1).trim();
            String val = vars.get(key);
            if (val == null) {
                throw new IllegalStateException("Undefined scenario variable: ${" + key + "}");
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(val));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    static M3uaType classifyM3ua(M3uaMessage msg) {
        int cls = msg.getMessageClass();
        int type = msg.getMessageType();
        if (cls == M3uaMessage.CLASS_TRANSFER && type == M3uaMessage.TYPE_DATA) return M3uaType.DATA;
        if (cls == M3uaMessage.CLASS_ASPSM) {
            return switch (type) {
                case M3uaMessage.TYPE_ASPUP -> M3uaType.ASPUP;
                case M3uaMessage.TYPE_ASPUP_ACK -> M3uaType.ASPUP_ACK;
                case M3uaMessage.TYPE_ASPDN -> M3uaType.ASPDN;
                case M3uaMessage.TYPE_ASPDN_ACK -> M3uaType.ASPDN_ACK;
                case M3uaMessage.TYPE_BEAT -> M3uaType.BEAT;
                case M3uaMessage.TYPE_BEAT_ACK -> M3uaType.BEAT_ACK;
                default -> null;
            };
        }
        if (cls == M3uaMessage.CLASS_ASPTM) {
            return switch (type) {
                case M3uaMessage.TYPE_ASPAC -> M3uaType.ASPAC;
                case M3uaMessage.TYPE_ASPAC_ACK -> M3uaType.ASPAC_ACK;
                case M3uaMessage.TYPE_ASPIA -> M3uaType.ASPIA;
                case M3uaMessage.TYPE_ASPIA_ACK -> M3uaType.ASPIA_ACK;
                default -> null;
            };
        }
        if (cls == M3uaMessage.CLASS_MGMT) {
            return switch (type) {
                case M3uaMessage.TYPE_NTFY -> M3uaType.NTFY;
                case M3uaMessage.TYPE_ERR -> M3uaType.ERR;
                default -> null;
            };
        }
        return null;
    }
}
