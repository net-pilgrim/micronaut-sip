package net.pilgrim.vxml.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * VoiceXML 3.0 (§6.7 Parseq Module) {@code <par>} parallel media presentation container.
 * Renders child media tracks concurrently (mixing PCM audio tracks and dispatching video tracks in parallel).
 */
public final class VxmlPar implements VxmlPromptContent {

    private final String cond;
    private final List<VxmlPromptContent> children;

    public VxmlPar(String cond, List<VxmlPromptContent> children) {
        this.cond = cond != null ? cond.trim() : null;
        this.children = children != null ? new ArrayList<>(children) : new ArrayList<>();
    }

    public String getCond() {
        return cond;
    }

    public List<VxmlPromptContent> getChildren() {
        return Collections.unmodifiableList(children);
    }

    @Override
    public String toString() {
        return "VxmlPar{cond='" + cond + "', children=" + children.size() + '}';
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VxmlPar that)) return false;
        return Objects.equals(cond, that.cond) && Objects.equals(children, that.children);
    }

    @Override
    public int hashCode() {
        return Objects.hash(cond, children);
    }
}
