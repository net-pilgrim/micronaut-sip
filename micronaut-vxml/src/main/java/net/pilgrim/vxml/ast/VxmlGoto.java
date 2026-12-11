package net.pilgrim.vxml.ast;

import java.util.Objects;

/**
 * VoiceXML {@code <goto next="..." expr="..." nextitem="..."/>} element.
 */
public final class VxmlGoto implements VxmlExecutable {

    private final String next;
    private final String expr;
    private final String nextItem;
    private final String exprItem;

    public VxmlGoto(String next, String expr, String nextItem) {
        this(next, expr, nextItem, null);
    }

    public VxmlGoto(String next, String expr, String nextItem, String exprItem) {
        this.next = next != null ? next.trim() : null;
        this.expr = expr != null ? expr.trim() : null;
        this.nextItem = nextItem != null ? nextItem.trim() : null;
        this.exprItem = exprItem != null ? exprItem.trim() : null;
    }

    public String getNext() {
        return next;
    }

    public String getExpr() {
        return expr;
    }

    public String getNextItem() {
        return nextItem;
    }

    public String getExprItem() {
        return exprItem;
    }

    @Override
    public String toString() {
        return "VxmlGoto{next='" + next + "', expr='" + expr + "', nextItem='" + nextItem + "', exprItem='" + exprItem + "'}";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VxmlGoto vxmlGoto)) return false;
        return Objects.equals(next, vxmlGoto.next)
                && Objects.equals(expr, vxmlGoto.expr)
                && Objects.equals(nextItem, vxmlGoto.nextItem)
                && Objects.equals(exprItem, vxmlGoto.exprItem);
    }

    @Override
    public int hashCode() {
        return Objects.hash(next, expr, nextItem, exprItem);
    }
}
