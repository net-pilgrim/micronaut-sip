package net.pilgrim.vxml.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * VoiceXML 2.1 / 3.0 {@code <data name="..." src="..." srcexpr="..." method="..." namelist="..."/>} element.
 * <p>
 * Fetches external XML data without triggering a dialog transition and binds the resulting
 * W3C DOM {@link org.w3c.dom.Document} into the active variable scope.
 */
public final class VxmlData implements VxmlFormItem, VxmlExecutable {

    private final String name;
    private final String src;
    private final String srcExpr;
    private final String method;
    private final List<String> namelist;
    private final String enctype;
    private final String fetchTimeout;
    private final String maxAge;
    private final String maxStale;
    private final String cond;

    public VxmlData(String name,
                    String src,
                    String srcExpr,
                    String method,
                    List<String> namelist,
                    String enctype,
                    String fetchTimeout,
                    String maxAge,
                    String maxStale,
                    String cond) {
        this.name = name != null ? name.trim() : "";
        this.src = src != null ? src.trim() : null;
        this.srcExpr = srcExpr != null ? srcExpr.trim() : null;
        this.method = method != null && !method.isBlank() ? method.trim().toLowerCase() : "get";
        this.namelist = namelist != null ? new ArrayList<>(namelist) : new ArrayList<>();
        this.enctype = enctype != null ? enctype.trim() : null;
        this.fetchTimeout = fetchTimeout != null ? fetchTimeout.trim() : null;
        this.maxAge = maxAge != null ? maxAge.trim() : null;
        this.maxStale = maxStale != null ? maxStale.trim() : null;
        this.cond = cond != null ? cond.trim() : null;
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public String getCond() {
        return cond;
    }

    public String getSrc() {
        return src;
    }

    public String getSrcExpr() {
        return srcExpr;
    }

    public String getMethod() {
        return method;
    }

    public List<String> getNamelist() {
        return Collections.unmodifiableList(namelist);
    }

    public String getEnctype() {
        return enctype;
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
        return "VxmlData{name='" + name + "', src='" + src + "', srcExpr='" + srcExpr + "', method='" + method + "'}";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VxmlData that)) return false;
        return Objects.equals(name, that.name)
                && Objects.equals(src, that.src)
                && Objects.equals(srcExpr, that.srcExpr)
                && Objects.equals(method, that.method)
                && Objects.equals(namelist, that.namelist)
                && Objects.equals(cond, that.cond);
    }

    @Override
    public int hashCode() {
        return Objects.hash(name, src, srcExpr, method, namelist, cond);
    }
}
