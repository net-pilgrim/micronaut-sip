package net.pilgrim.vxml.ast;

import java.util.Objects;

/**
 * VoiceXML 2.1 (§7) {@code <mark name="..." | nameexpr="..."/>} prompt bookmark element.
 * <p>
 * Records marker names and playback offsets for {@code application.lastresult$.markname}
 * and {@code application.lastresult$.marktime}.
 */
public final class VxmlMark implements VxmlPromptContent {

    private final String name;
    private final String nameExpr;

    public VxmlMark(String name, String nameExpr) {
        this.name = name != null ? name.trim() : null;
        this.nameExpr = nameExpr != null ? nameExpr.trim() : null;
    }

    public String getName() {
        return name;
    }

    public String getNameExpr() {
        return nameExpr;
    }

    @Override
    public String toString() {
        return "VxmlMark{name='" + name + "', nameExpr='" + nameExpr + "'}";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VxmlMark that)) return false;
        return Objects.equals(name, that.name) && Objects.equals(nameExpr, that.nameExpr);
    }

    @Override
    public int hashCode() {
        return Objects.hash(name, nameExpr);
    }
}
