package net.pilgrim.vxml.ast;

import java.util.Objects;

/**
 * VoiceXML 2.1 (§4) {@code <script src="..." srcexpr="...">...</script>} element.
 */
public final class VxmlScript implements VxmlFormItem, VxmlExecutable {

    private final String src;
    private final String srcExpr;
    private final String inlineContent;
    private final String charset;
    private final String fetchTimeout;
    private final String maxAge;
    private final String maxStale;

    public VxmlScript(String src,
                      String srcExpr,
                      String inlineContent,
                      String charset,
                      String fetchTimeout,
                      String maxAge,
                      String maxStale) {
        this.src = src != null ? src.trim() : null;
        this.srcExpr = srcExpr != null ? srcExpr.trim() : null;
        this.inlineContent = inlineContent != null ? inlineContent.trim() : null;
        this.charset = charset != null ? charset.trim() : null;
        this.fetchTimeout = fetchTimeout != null ? fetchTimeout.trim() : null;
        this.maxAge = maxAge != null ? maxAge.trim() : null;
        this.maxStale = maxStale != null ? maxStale.trim() : null;
    }

    public VxmlScript(String src, String srcExpr, String inlineContent) {
        this(src, srcExpr, inlineContent, null, null, null, null);
    }

    @Override
    public String getName() {
        return null;
    }

    @Override
    public String getCond() {
        return null;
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

    public String getCharset() {
        return charset;
    }

    public String getFetchTimeout() {
        return fetchTimeout;
    }

    public String getMaxAge() {
        return maxAge;
    }

    public String getMaxStale() {
        return maxStale;
    }

    @Override
    public String toString() {
        return "VxmlScript{src='" + src + "', srcExpr='" + srcExpr + "'}";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VxmlScript that)) return false;
        return Objects.equals(src, that.src)
                && Objects.equals(srcExpr, that.srcExpr)
                && Objects.equals(inlineContent, that.inlineContent);
    }

    @Override
    public int hashCode() {
        return Objects.hash(src, srcExpr, inlineContent);
    }
}
