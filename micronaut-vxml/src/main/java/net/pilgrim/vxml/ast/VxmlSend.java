package net.pilgrim.vxml.ast;

import java.util.Objects;

/**
 * VoiceXML 3.0 / SCXML {@code <send event="..." delay="..." sendid="..." namelist="..."/>}
 * and {@code <raise event="..."/>} event dispatch element.
 */
public final class VxmlSend implements VxmlExecutable {

    private final String event;
    private final String eventExpr;
    private final String target;
    private final String targetType;
    private final String sendId;
    private final String delay;
    private final String namelist;

    public VxmlSend(String event,
                    String eventExpr,
                    String target,
                    String targetType,
                    String sendId,
                    String delay,
                    String namelist) {
        this.event = event != null ? event.trim() : null;
        this.eventExpr = eventExpr != null ? eventExpr.trim() : null;
        this.target = target != null ? target.trim() : null;
        this.targetType = targetType != null ? targetType.trim() : null;
        this.sendId = sendId != null ? sendId.trim() : null;
        this.delay = delay != null ? delay.trim() : null;
        this.namelist = namelist != null ? namelist.trim() : null;
    }

    public String getEvent() {
        return event;
    }

    public String getEventExpr() {
        return eventExpr;
    }

    public String getTarget() {
        return target;
    }

    public String getTargetType() {
        return targetType;
    }

    public String getSendId() {
        return sendId;
    }

    public String getDelay() {
        return delay;
    }

    public String getNamelist() {
        return namelist;
    }

    @Override
    public String toString() {
        return "VxmlSend{event='" + event + "', delay='" + delay + "', sendId='" + sendId + "'}";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VxmlSend that)) return false;
        return Objects.equals(event, that.event)
                && Objects.equals(eventExpr, that.eventExpr)
                && Objects.equals(sendId, that.sendId)
                && Objects.equals(delay, that.delay)
                && Objects.equals(namelist, that.namelist);
    }

    @Override
    public int hashCode() {
        return Objects.hash(event, eventExpr, sendId, delay, namelist);
    }
}
