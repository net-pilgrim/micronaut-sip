package net.pilgrim.vxml.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * VoiceXML 3.0 (§6.5 Builtin SSML Module) SSML markup element
 * ({@code <speak>}, {@code <break>}, {@code <say-as>}, {@code <emphasis>}, {@code <prosody>}, {@code <s>}, {@code <p>}).
 */
public final class VxmlSsml implements VxmlPromptContent {

    private final String tagName;
    private final Map<String, String> attributes;
    private final List<VxmlPromptContent> children;

    public VxmlSsml(String tagName, Map<String, String> attributes, List<VxmlPromptContent> children) {
        this.tagName = Objects.requireNonNull(tagName, "SSML tagName cannot be null").trim().toLowerCase();
        this.attributes = attributes != null ? new LinkedHashMap<>(attributes) : new LinkedHashMap<>();
        this.children = children != null ? new ArrayList<>(children) : new ArrayList<>();
    }

    public String getTagName() {
        return tagName;
    }

    public Map<String, String> getAttributes() {
        return Collections.unmodifiableMap(attributes);
    }

    public String getAttribute(String name) {
        return attributes.get(name);
    }

    public List<VxmlPromptContent> getChildren() {
        return Collections.unmodifiableList(children);
    }

    @Override
    public String toString() {
        return "VxmlSsml{tagName='" + tagName + "', attributes=" + attributes + '}';
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VxmlSsml that)) return false;
        return Objects.equals(tagName, that.tagName)
                && Objects.equals(attributes, that.attributes)
                && Objects.equals(children, that.children);
    }

    @Override
    public int hashCode() {
        return Objects.hash(tagName, attributes, children);
    }
}
