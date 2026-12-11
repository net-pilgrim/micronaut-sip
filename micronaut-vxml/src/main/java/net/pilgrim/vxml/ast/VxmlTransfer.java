package net.pilgrim.vxml.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * VoiceXML 2.1 (§9) {@code <transfer name="..." dest="..." destexpr="..." type="bridge|blind|consultation" ...>}
 * form item supporting blind, bridged, and consultation telephony call transfers.
 */
public final class VxmlTransfer implements VxmlFormItem {

    public enum Type {
        BLIND,
        BRIDGE,
        CONSULTATION;

        public static Type parse(String typeAttr, String bridgeAttr) {
            if (typeAttr != null && !typeAttr.isBlank()) {
                return switch (typeAttr.trim().toLowerCase()) {
                    case "bridge" -> BRIDGE;
                    case "consultation" -> CONSULTATION;
                    default -> BLIND;
                };
            }
            if ("true".equalsIgnoreCase(bridgeAttr)) {
                return BRIDGE;
            }
            return BLIND;
        }
    }

    private final String name;
    private final String cond;
    private final String expr;
    private final String dest;
    private final String destExpr;
    private final Type type;
    private final long connectTimeoutMs;
    private final long maxTimeMs;
    private final String transferAudio;
    private final String aai;
    private final String aaiExpr;
    private final List<VxmlPrompt> prompts;
    private final VxmlFilled filled;
    private final List<VxmlCatch> catches;

    public VxmlTransfer(String name,
                        String cond,
                        String expr,
                        String dest,
                        String destExpr,
                        Type type,
                        long connectTimeoutMs,
                        long maxTimeMs,
                        String transferAudio,
                        String aai,
                        String aaiExpr,
                        List<VxmlPrompt> prompts,
                        VxmlFilled filled,
                        List<VxmlCatch> catches) {
        this.name = name != null && !name.isBlank() ? name.trim() : "transfer";
        this.cond = cond != null ? cond.trim() : null;
        this.expr = expr != null ? expr.trim() : null;
        this.dest = dest != null ? dest.trim() : null;
        this.destExpr = destExpr != null ? destExpr.trim() : null;
        this.type = type != null ? type : Type.BLIND;
        this.connectTimeoutMs = connectTimeoutMs > 0 ? connectTimeoutMs : 30_000L;
        this.maxTimeMs = maxTimeMs;
        this.transferAudio = transferAudio != null ? transferAudio.trim() : null;
        this.aai = aai != null ? aai.trim() : null;
        this.aaiExpr = aaiExpr != null ? aaiExpr.trim() : null;
        this.prompts = prompts != null ? new ArrayList<>(prompts) : new ArrayList<>();
        this.filled = filled;
        this.catches = catches != null ? new ArrayList<>(catches) : new ArrayList<>();
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public String getCond() {
        return cond;
    }

    public String getExpr() {
        return expr;
    }

    public String getDest() {
        return dest;
    }

    public String getDestExpr() {
        return destExpr;
    }

    public Type getType() {
        return type;
    }

    public long getConnectTimeoutMs() {
        return connectTimeoutMs;
    }

    public long getMaxTimeMs() {
        return maxTimeMs;
    }

    public String getTransferAudio() {
        return transferAudio;
    }

    public String getAai() {
        return aai;
    }

    public String getAaiExpr() {
        return aaiExpr;
    }

    public List<VxmlPrompt> getPrompts() {
        return Collections.unmodifiableList(prompts);
    }

    public VxmlFilled getFilled() {
        return filled;
    }

    public List<VxmlCatch> getCatches() {
        return Collections.unmodifiableList(catches);
    }

    @Override
    public String toString() {
        return "VxmlTransfer{name='" + name + "', dest='" + dest + "', destExpr='" + destExpr + "', type=" + type + '}';
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VxmlTransfer that)) return false;
        return connectTimeoutMs == that.connectTimeoutMs
                && maxTimeMs == that.maxTimeMs
                && Objects.equals(name, that.name)
                && Objects.equals(dest, that.dest)
                && Objects.equals(destExpr, that.destExpr)
                && type == that.type;
    }

    @Override
    public int hashCode() {
        return Objects.hash(name, dest, destExpr, type, connectTimeoutMs, maxTimeMs);
    }
}
