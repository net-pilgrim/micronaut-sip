package net.pilgrim.vxml.ast;

import java.util.Objects;

/**
 * VoiceXML 3.0 / SCXML {@code <cancel sendid="..."/>} element for cancelling scheduled events.
 */
public final class VxmlCancel implements VxmlExecutable {

    private final String sendId;

    public VxmlCancel(String sendId) {
        this.sendId = sendId != null ? sendId.trim() : null;
    }

    public String getSendId() {
        return sendId;
    }

    @Override
    public String toString() {
        return "VxmlCancel{sendId='" + sendId + "'}";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VxmlCancel that)) return false;
        return Objects.equals(sendId, that.sendId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(sendId);
    }
}
