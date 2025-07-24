package net.pilgrim.vxml.ast;

import java.util.Objects;

/**
 * VoiceXML 2.0 / 2.1 (§3 {@code srcexpr}) / 3.0 (§6.1–6.3 Grammar & External Grammar Module)
 * {@code <grammar mode="..." type="..." src="..." srcexpr="..." weight="...">} element.
 */
public class VxmlGrammar implements VxmlNode {

    private final String mode;
    private final String type;
    private final String src;
    private final String srcExpr;
    private final String inlineContent;
    private final String root;
    private final String xmlLang;
    private final String version;
    private final double weight;
    private final String fetchTimeout;
    private final String fetchHint;
    private final String maxAge;
    private final String maxStale;
    private final boolean externalGrammarElement;

    public VxmlGrammar(String mode, String type, String src, String inlineContent) {
        this(mode, type, src, inlineContent, null, null, null);
    }

    public VxmlGrammar(String mode, String type, String src, String inlineContent, String root, String xmlLang, String version) {
        this(mode, type, src, null, inlineContent, root, xmlLang, version, 1.0, null, null, null, null, false);
    }

    public VxmlGrammar(String mode,
                       String type,
                       String src,
                       String srcExpr,
                       String inlineContent,
                       String root,
                       String xmlLang,
                       String version,
                       double weight,
                       String fetchTimeout,
                       String fetchHint,
                       String maxAge,
                       String maxStale,
                       boolean externalGrammarElement) {
        this.mode = mode != null ? mode.trim() : null;
        this.type = type != null ? type.trim() : null;
        this.src = src != null ? src.trim() : null;
        this.srcExpr = srcExpr != null ? srcExpr.trim() : null;
        this.inlineContent = inlineContent != null ? inlineContent.trim() : null;
        this.root = root != null ? root.trim() : null;
        this.xmlLang = xmlLang != null ? xmlLang.trim() : null;
        this.version = version != null ? version.trim() : null;
        this.weight = weight > 0 ? weight : 1.0;
        this.fetchTimeout = fetchTimeout != null ? fetchTimeout.trim() : null;
        this.fetchHint = fetchHint != null ? fetchHint.trim() : null;
        this.maxAge = maxAge != null ? maxAge.trim() : null;
        this.maxStale = maxStale != null ? maxStale.trim() : null;
        this.externalGrammarElement = externalGrammarElement;
    }

    public String getMode() {
        return mode;
    }

    public String getType() {
        return type;
    }

    public String getSrc() {
        return src;
    }

    public String getSrcExpr() {
        return srcExpr;
    }

    public String getInlineContent() {
        return inlineContent;
    }

    public String getRoot() {
        return root;
    }

    public String getXmlLang() {
        return xmlLang;
    }

    public String getVersion() {
        return version;
    }

    public double getWeight() {
        return weight;
    }

    public String getFetchTimeout() {
        return fetchTimeout;
    }

    public String getFetchHint() {
        return fetchHint;
    }

    public String getMaxAge() {
        return maxAge;
    }

    public String getMaxStale() {
        return maxStale;
    }

    public boolean isExternalGrammarElement() {
        return externalGrammarElement;
    }

    @Override
    public String toString() {
        return "VxmlGrammar{mode='" + mode + "', type='" + type + "', src='" + src + "', srcExpr='" + srcExpr + "', weight=" + weight + '}';
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VxmlGrammar that)) return false;
        return Double.compare(that.weight, weight) == 0
                && externalGrammarElement == that.externalGrammarElement
                && Objects.equals(mode, that.mode)
                && Objects.equals(type, that.type)
                && Objects.equals(src, that.src)
                && Objects.equals(srcExpr, that.srcExpr)
                && Objects.equals(inlineContent, that.inlineContent);
    }

    @Override
    public int hashCode() {
        return Objects.hash(mode, type, src, srcExpr, inlineContent, weight, externalGrammarElement);
    }
}
