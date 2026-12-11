package net.pilgrim.vxml.ast;

import java.util.Objects;

/**
 * VoiceXML {@code <param name="..." expr="..." value="..."/>} element for passing arguments to {@code <subdialog>}.
 */
public final class VxmlParam implements VxmlNode {

    private final String name;
    private final String expr;
    private final String value;

    public VxmlParam(String name, String expr, String value) {
        this.name = Objects.requireNonNull(name, "param name cannot be null").trim();
        this.expr = expr != null ? expr.trim() : null;
        this.value = value != null ? value.trim() : null;
    }

    public String getName() {
        return name;
    }

    public String getExpr() {
        return expr;
    }

    public String getValue() {
        return value;
    }

    @Override
    public String toString() {
        return "VxmlParam{name='" + name + "', expr='" + expr + "', value='" + value + "'}";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VxmlParam that)) return false;
        return Objects.equals(name, that.name) && Objects.equals(expr, that.expr) && Objects.equals(value, that.value);
    }

    @Override
    public int hashCode() {
        return Objects.hash(name, expr, value);
    }
}
