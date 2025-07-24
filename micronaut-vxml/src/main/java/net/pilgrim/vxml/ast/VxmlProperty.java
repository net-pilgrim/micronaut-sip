package net.pilgrim.vxml.ast;

import java.util.Objects;

/**
 * VoiceXML {@code <property name="..." value="..."/>} configuration element
 * (e.g. {@code recordutterance}, {@code timeout}, {@code bargein}, {@code inputmodes}).
 */
public final class VxmlProperty implements VxmlNode {

    private final String name;
    private final String value;

    public VxmlProperty(String name, String value) {
        this.name = Objects.requireNonNull(name, "property name cannot be null").trim();
        this.value = value != null ? value.trim() : "";
    }

    public String getName() {
        return name;
    }

    public String getValue() {
        return value;
    }

    @Override
    public String toString() {
        return "VxmlProperty{name='" + name + "', value='" + value + "'}";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VxmlProperty that)) return false;
        return Objects.equals(name, that.name) && Objects.equals(value, that.value);
    }

    @Override
    public int hashCode() {
        return Objects.hash(name, value);
    }
}
