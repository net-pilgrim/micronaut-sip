package net.pilgrim.vxml.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * VoiceXML 3.0 (§6.6 Media Module) {@code <media>} element.
 * <p>
 * Generalizes {@code <audio>} for audio, video, and multimedia streams with clipping
 * ({@code clipBegin}/{@code clipEnd}), repetition ({@code repeatCount}), playback speed,
 * gain ({@code soundLevel}), conditional selection ({@code cond}), dynamic {@code srcexpr},
 * and fallback child content.
 */
public final class VxmlMediaElement implements VxmlPromptContent, VxmlExecutable {

    private final String src;
    private final String srcExpr;
    private final String type;
    private final String cond;
    private final long clipBeginMs;
    private final long clipEndMs;
    private final int repeatCount;
    private final double speed;
    private final double soundLevelDb;
    private final List<VxmlPromptContent> fallbackContents;

    public VxmlMediaElement(String src,
                            String srcExpr,
                            String type,
                            String cond,
                            long clipBeginMs,
                            long clipEndMs,
                            int repeatCount,
                            double speed,
                            double soundLevelDb,
                            List<VxmlPromptContent> fallbackContents) {
        this.src = src != null ? src.trim() : null;
        this.srcExpr = srcExpr != null ? srcExpr.trim() : null;
        this.type = type != null ? type.trim() : null;
        this.cond = cond != null ? cond.trim() : null;
        this.clipBeginMs = Math.max(0L, clipBeginMs);
        this.clipEndMs = clipEndMs;
        this.repeatCount = Math.max(1, repeatCount);
        this.speed = speed > 0 ? speed : 1.0;
        this.soundLevelDb = soundLevelDb;
        this.fallbackContents = fallbackContents != null ? new ArrayList<>(fallbackContents) : new ArrayList<>();
    }

    public String getSrc() {
        return src;
    }

    public String getSrcExpr() {
        return srcExpr;
    }

    public String getType() {
        return type;
    }

    public String getCond() {
        return cond;
    }

    public long getClipBeginMs() {
        return clipBeginMs;
    }

    public long getClipEndMs() {
        return clipEndMs;
    }

    public int getRepeatCount() {
        return repeatCount;
    }

    public double getSpeed() {
        return speed;
    }

    public double getSoundLevelDb() {
        return soundLevelDb;
    }

    public List<VxmlPromptContent> getFallbackContents() {
        return Collections.unmodifiableList(fallbackContents);
    }

    @Override
    public String toString() {
        return "VxmlMediaElement{src='" + src + "', srcExpr='" + srcExpr + "', type='" + type + "', repeatCount=" + repeatCount + '}';
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VxmlMediaElement that)) return false;
        return clipBeginMs == that.clipBeginMs
                && clipEndMs == that.clipEndMs
                && repeatCount == that.repeatCount
                && Double.compare(that.speed, speed) == 0
                && Double.compare(that.soundLevelDb, soundLevelDb) == 0
                && Objects.equals(src, that.src)
                && Objects.equals(srcExpr, that.srcExpr)
                && Objects.equals(type, that.type)
                && Objects.equals(cond, that.cond)
                && Objects.equals(fallbackContents, that.fallbackContents);
    }

    @Override
    public int hashCode() {
        return Objects.hash(src, srcExpr, type, cond, clipBeginMs, clipEndMs, repeatCount, speed, soundLevelDb, fallbackContents);
    }
}
