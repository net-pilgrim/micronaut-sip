package net.pilgrim.vxml.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * VoiceXML 3.0 Speaker Identification &amp; Verification (SIV) Module
 * {@code <speaker name="..." mode="verify|identify|enroll" claimant="..." claimantexpr="..." threshold="..." maxtime="...">}
 * form item.
 */
public final class VxmlSpeaker implements VxmlFormItem {

    public enum Mode {
        VERIFY,
        IDENTIFY,
        ENROLL;

        public static Mode parse(String val) {
            if (val == null || val.isBlank()) {
                return VERIFY;
            }
            return switch (val.trim().toLowerCase()) {
                case "identify" -> IDENTIFY;
                case "enroll" -> ENROLL;
                default -> VERIFY;
            };
        }
    }

    private final String name;
    private final String cond;
    private final String expr;
    private final Mode mode;
    private final String claimant;
    private final String claimantExpr;
    private final double threshold;
    private final long maxtimeMs;
    private final boolean beep;
    private final List<VxmlPrompt> prompts;
    private final VxmlFilled filled;
    private final List<VxmlCatch> catches;

    public VxmlSpeaker(String name,
                       String cond,
                       String expr,
                       Mode mode,
                       String claimant,
                       String claimantExpr,
                       double threshold,
                       long maxtimeMs,
                       boolean beep,
                       List<VxmlPrompt> prompts,
                       VxmlFilled filled,
                       List<VxmlCatch> catches) {
        this.name = name != null && !name.isBlank() ? name.trim() : "speaker";
        this.cond = cond != null ? cond.trim() : null;
        this.expr = expr != null ? expr.trim() : null;
        this.mode = mode != null ? mode : Mode.VERIFY;
        this.claimant = claimant != null ? claimant.trim() : null;
        this.claimantExpr = claimantExpr != null ? claimantExpr.trim() : null;
        this.threshold = threshold > 0 ? threshold : 0.7;
        this.maxtimeMs = maxtimeMs > 0 ? maxtimeMs : 10_000L;
        this.beep = beep;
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

    public Mode getMode() {
        return mode;
    }

    public String getClaimant() {
        return claimant;
    }

    public String getClaimantExpr() {
        return claimantExpr;
    }

    public double getThreshold() {
        return threshold;
    }

    public long getMaxtimeMs() {
        return maxtimeMs;
    }

    public boolean isBeep() {
        return beep;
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
        return "VxmlSpeaker{name='" + name + "', mode=" + mode + ", claimant='" + claimant + "', threshold=" + threshold + '}';
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VxmlSpeaker that)) return false;
        return Double.compare(that.threshold, threshold) == 0
                && maxtimeMs == that.maxtimeMs
                && beep == that.beep
                && Objects.equals(name, that.name)
                && mode == that.mode
                && Objects.equals(claimant, that.claimant)
                && Objects.equals(claimantExpr, that.claimantExpr);
    }

    @Override
    public int hashCode() {
        return Objects.hash(name, mode, claimant, claimantExpr, threshold, maxtimeMs, beep);
    }
}
