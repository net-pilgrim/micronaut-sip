package net.pilgrim.vxml.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * VoiceXML {@code <return namelist="..." event="..." eventexpr="..." message="..." messageexpr="..."/>} element
 * used to return values or events from a {@code <subdialog>} back to its caller.
 */
public final class VxmlReturn implements VxmlExecutable {

    private final List<String> namelist;
    private final String event;
    private final String eventExpr;
    private final String message;
    private final String messageExpr;

    public VxmlReturn(List<String> namelist, String event, String eventExpr, String message, String messageExpr) {
        this.namelist = namelist != null ? new ArrayList<>(namelist) : new ArrayList<>();
        this.event = event != null ? event.trim() : null;
        this.eventExpr = eventExpr != null ? eventExpr.trim() : null;
        this.message = message != null ? message.trim() : null;
        this.messageExpr = messageExpr != null ? messageExpr.trim() : null;
    }

    public List<String> getNamelist() {
        return Collections.unmodifiableList(namelist);
    }

    public String getEvent() {
        return event;
    }

    public String getEventExpr() {
        return eventExpr;
    }

    public String getMessage() {
        return message;
    }

    public String getMessageExpr() {
        return messageExpr;
    }

    @Override
    public String toString() {
        return "VxmlReturn{namelist=" + namelist + ", event='" + event + "'}";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VxmlReturn that)) return false;
        return Objects.equals(namelist, that.namelist)
                && Objects.equals(event, that.event)
                && Objects.equals(eventExpr, that.eventExpr)
                && Objects.equals(message, that.message)
                && Objects.equals(messageExpr, that.messageExpr);
    }

    @Override
    public int hashCode() {
        return Objects.hash(namelist, event, eventExpr, message, messageExpr);
    }
}
