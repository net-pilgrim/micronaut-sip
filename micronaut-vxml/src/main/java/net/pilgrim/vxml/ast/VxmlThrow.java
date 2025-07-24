package net.pilgrim.vxml.ast;

import java.util.Objects;

/**
 * VoiceXML {@code <throw event="..." eventexpr="..." message="..." messageexpr="..."/>} element.
 */
public final class VxmlThrow implements VxmlExecutable {

    private final String event;
    private final String eventExpr;
    private final String message;
    private final String messageExpr;

    public VxmlThrow(String event, String eventExpr, String message, String messageExpr) {
        this.event = event != null ? event.trim() : null;
        this.eventExpr = eventExpr != null ? eventExpr.trim() : null;
        this.message = message != null ? message.trim() : null;
        this.messageExpr = messageExpr != null ? messageExpr.trim() : null;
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
        return "VxmlThrow{event='" + event + "', eventExpr='" + eventExpr + "', message='" + message + "'}";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VxmlThrow that)) return false;
        return Objects.equals(event, that.event)
                && Objects.equals(eventExpr, that.eventExpr)
                && Objects.equals(message, that.message)
                && Objects.equals(messageExpr, that.messageExpr);
    }

    @Override
    public int hashCode() {
        return Objects.hash(event, eventExpr, message, messageExpr);
    }
}
