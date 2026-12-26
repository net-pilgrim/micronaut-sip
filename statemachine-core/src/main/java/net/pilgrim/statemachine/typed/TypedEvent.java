package net.pilgrim.statemachine.typed;

import net.pilgrim.statemachine.model.Event;

import java.util.Collections;
import java.util.Map;

/**
 * Strongly typed event wrapper combining an enum event identifier with the underlying {@link Event}.
 */
public record TypedEvent<E extends Enum<E>>(E type, Event raw) {

    public static final String PAYLOAD_KEY = "payload";

    public Object payload() {
        return raw != null ? raw.getData().get(PAYLOAD_KEY) : null;
    }

    @SuppressWarnings("unchecked")
    public <T> T payloadAs(Class<T> payloadType) {
        Object val = payload();
        return payloadType.isInstance(val) ? (T) val : null;
    }

    public Object get(String key) {
        return raw != null ? raw.getData().get(key) : null;
    }

    public Map<String, Object> data() {
        return raw != null ? raw.getData() : Collections.emptyMap();
    }
}
