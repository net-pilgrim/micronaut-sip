package net.pilgrim.sgw.m3ua;

import java.io.ByteArrayOutputStream;
import java.util.*;

/**
 * RFC 4666 M3UA (SS7 MTP3-User Adaptation Layer) Message.
 */
public class M3uaMessage {

    // Message Classes
    public static final int CLASS_MGMT = 0;
    public static final int CLASS_TRANSFER = 1;
    public static final int CLASS_SSNM = 2;
    public static final int CLASS_ASPSM = 3;
    public static final int CLASS_ASPTM = 4;
    public static final int CLASS_RKM = 9;

    // Transfer Message Types (Class 1)
    public static final int TYPE_DATA = 1;

    // ASPSM Message Types (Class 3)
    public static final int TYPE_ASPUP = 1;
    public static final int TYPE_ASPDN = 2;
    public static final int TYPE_BEAT = 3;
    public static final int TYPE_ASPUP_ACK = 4;
    public static final int TYPE_ASPDN_ACK = 5;
    public static final int TYPE_BEAT_ACK = 6;

    // ASPTM Message Types (Class 4)
    public static final int TYPE_ASPAC = 1;
    public static final int TYPE_ASPIA = 2;
    public static final int TYPE_ASPAC_ACK = 3;
    public static final int TYPE_ASPIA_ACK = 4;

    // MGMT Message Types (Class 0)
    public static final int TYPE_ERR = 0;
    public static final int TYPE_NTFY = 1;

    private int version = 1;
    private int reserved = 0;
    private int messageClass;
    private int messageType;
    private final List<M3uaParameter> parameters = new ArrayList<>();

    public M3uaMessage() {}

    public M3uaMessage(int messageClass, int messageType) {
        this.messageClass = messageClass;
        this.messageType = messageType;
    }

    public static M3uaMessage aspUp() {
        return new M3uaMessage(CLASS_ASPSM, TYPE_ASPUP);
    }

    public static M3uaMessage aspUpAck() {
        return new M3uaMessage(CLASS_ASPSM, TYPE_ASPUP_ACK);
    }

    public static M3uaMessage aspDown() {
        return new M3uaMessage(CLASS_ASPSM, TYPE_ASPDN);
    }

    public static M3uaMessage aspDownAck() {
        return new M3uaMessage(CLASS_ASPSM, TYPE_ASPDN_ACK);
    }

    public static M3uaMessage aspActive(int trafficModeType) {
        M3uaMessage msg = new M3uaMessage(CLASS_ASPTM, TYPE_ASPAC);
        msg.addParameter(M3uaParameter.ofInt(M3uaParameter.TAG_TRAFFIC_MODE_TYPE, trafficModeType));
        return msg;
    }

    public static M3uaMessage aspActiveAck() {
        return new M3uaMessage(CLASS_ASPTM, TYPE_ASPAC_ACK);
    }

    public static M3uaMessage aspInactive() {
        return new M3uaMessage(CLASS_ASPTM, TYPE_ASPIA);
    }

    public static M3uaMessage aspInactiveAck() {
        return new M3uaMessage(CLASS_ASPTM, TYPE_ASPIA_ACK);
    }

    public static M3uaMessage notify(int statusType, int statusInfo) {
        M3uaMessage msg = new M3uaMessage(CLASS_MGMT, TYPE_NTFY);
        msg.addParameter(M3uaParameter.ofInt(M3uaParameter.TAG_STATUS, ((statusType & 0xFFFF) << 16) | (statusInfo & 0xFFFF)));
        return msg;
    }

    public static M3uaMessage beat() {
        return new M3uaMessage(CLASS_ASPSM, TYPE_BEAT);
    }

    public static M3uaMessage beat(byte[] heartbeatData) {
        M3uaMessage msg = beat();
        if (heartbeatData != null && heartbeatData.length > 0) {
            msg.addParameter(new M3uaParameter(M3uaParameter.TAG_HEARTBEAT_DATA, heartbeatData));
        }
        return msg;
    }

    public static M3uaMessage beatAck() {
        return new M3uaMessage(CLASS_ASPSM, TYPE_BEAT_ACK);
    }

    /**
     * Builds an RFC 4666 §3.5.6 BEAT_ACK echoing any Heartbeat Data TLV from the received BEAT.
     */
    public static M3uaMessage beatAck(M3uaMessage beat) {
        M3uaMessage ack = beatAck();
        if (beat != null) {
            beat.findParameter(M3uaParameter.TAG_HEARTBEAT_DATA)
                    .ifPresent(p -> ack.addParameter(new M3uaParameter(M3uaParameter.TAG_HEARTBEAT_DATA, p.getValue().clone())));
        }
        return ack;
    }

    public record ProtocolData(int opc, int dpc, int si, int ni, int mp, int sls, byte[] userData) {}

    public Optional<ProtocolData> parseProtocolData() {
        Optional<M3uaParameter> param = findParameter(M3uaParameter.TAG_PROTOCOL_DATA);
        if (param.isEmpty() || param.get().getValue().length <= 12) {
            return Optional.empty();
        }
        byte[] pd = param.get().getValue();
        int opc = ((pd[0] & 0xFF) << 24) | ((pd[1] & 0xFF) << 16) | ((pd[2] & 0xFF) << 8) | (pd[3] & 0xFF);
        int dpc = ((pd[4] & 0xFF) << 24) | ((pd[5] & 0xFF) << 16) | ((pd[6] & 0xFF) << 8) | (pd[7] & 0xFF);
        int si = pd[8] & 0xFF;
        int ni = pd[9] & 0xFF;
        int mp = pd[10] & 0xFF;
        int sls = pd[11] & 0xFF;
        byte[] userData = Arrays.copyOfRange(pd, 12, pd.length);
        return Optional.of(new ProtocolData(opc, dpc, si, ni, mp, sls, userData));
    }

    public static M3uaMessage data(int opc, int dpc, int si, int ni, int mp, int sls, byte[] sccpData) {
        M3uaMessage msg = new M3uaMessage(CLASS_TRANSFER, TYPE_DATA);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // OPC (4 bytes)
        out.write((opc >> 24) & 0xFF);
        out.write((opc >> 16) & 0xFF);
        out.write((opc >> 8) & 0xFF);
        out.write(opc & 0xFF);

        // DPC (4 bytes)
        out.write((dpc >> 24) & 0xFF);
        out.write((dpc >> 16) & 0xFF);
        out.write((dpc >> 8) & 0xFF);
        out.write(dpc & 0xFF);

        // SI, NI, MP, SLS (1 byte each)
        out.write(si & 0xFF);
        out.write(ni & 0xFF);
        out.write(mp & 0xFF);
        out.write(sls & 0xFF);

        // User Data (SCCP bytes)
        if (sccpData != null) {
            out.writeBytes(sccpData);
        }

        msg.addParameter(new M3uaParameter(M3uaParameter.TAG_PROTOCOL_DATA, out.toByteArray()));
        return msg;
    }

    public int getVersion() {
        return version;
    }

    public void setVersion(int version) {
        this.version = version;
    }

    public int getReserved() {
        return reserved;
    }

    public void setReserved(int reserved) {
        this.reserved = reserved;
    }

    public int getMessageClass() {
        return messageClass;
    }

    public void setMessageClass(int messageClass) {
        this.messageClass = messageClass;
    }

    public int getMessageType() {
        return messageType;
    }

    public void setMessageType(int messageType) {
        this.messageType = messageType;
    }

    public List<M3uaParameter> getParameters() {
        return Collections.unmodifiableList(parameters);
    }

    public void addParameter(M3uaParameter param) {
        if (param != null) {
            parameters.add(param);
        }
    }

    public Optional<M3uaParameter> findParameter(int tag) {
        for (M3uaParameter p : parameters) {
            if (p.getTag() == tag) {
                return Optional.of(p);
            }
        }
        return Optional.empty();
    }
}
