package net.pilgrim.vxml.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * VoiceXML 2.1 (§5) {@code <subdialog name="..." src="..." srcexpr="..." cond="..." expr="...">} form item.
 */
public final class VxmlSubdialog implements VxmlFormItem {

    private final String name;
    private final String src;
    private final String srcExpr;
    private final String cond;
    private final String expr;
    private final String method;
    private final List<String> namelist;
    private final List<VxmlParam> params;
    private final List<VxmlPrompt> prompts;
    private final VxmlFilled filled;
    private final List<VxmlCatch> catches;

    public VxmlSubdialog(String name,
                         String src,
                         String srcExpr,
                         String cond,
                         String expr,
                         String method,
                         List<String> namelist,
                         List<VxmlParam> params,
                         List<VxmlPrompt> prompts,
                         VxmlFilled filled,
                         List<VxmlCatch> catches) {
        this.name = Objects.requireNonNull(name, "subdialog name cannot be null").trim();
        this.src = src != null ? src.trim() : null;
        this.srcExpr = srcExpr != null ? srcExpr.trim() : null;
        this.cond = cond != null ? cond.trim() : null;
        this.expr = expr != null ? expr.trim() : null;
        this.method = method != null && !method.isBlank() ? method.trim().toLowerCase() : "get";
        this.namelist = namelist != null ? new ArrayList<>(namelist) : new ArrayList<>();
        this.params = params != null ? new ArrayList<>(params) : new ArrayList<>();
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

    public String getSrc() {
        return src;
    }

    public String getSrcExpr() {
        return srcExpr;
    }

    public String getExpr() {
        return expr;
    }

    public String getMethod() {
        return method;
    }

    public List<String> getNamelist() {
        return Collections.unmodifiableList(namelist);
    }

    public List<VxmlParam> getParams() {
        return Collections.unmodifiableList(params);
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
        return "VxmlSubdialog{name='" + name + "', src='" + src + "', srcExpr='" + srcExpr + "'}";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VxmlSubdialog that)) return false;
        return Objects.equals(name, that.name)
                && Objects.equals(src, that.src)
                && Objects.equals(srcExpr, that.srcExpr)
                && Objects.equals(cond, that.cond);
    }

    @Override
    public int hashCode() {
        return Objects.hash(name, src, srcExpr, cond);
    }
}
