package net.pilgrim.vxml.runtime;

import java.time.Instant;
import java.util.Map;

public record VxmlTraceEvent(
        Instant timestamp,
        String callId,
        Type type,
        Map<String, Object> attributes
) {
    public enum Type {
        SESSION_START,
        STATE_CHANGE,
        FORM_ENTER,
        FIELD_ENTER,
        PROMPT_PLAY,
        PROMPT_END,
        BARGE_IN,
        DTMF_RECEIVED,
        SPEECH_RECEIVED,
        GRAMMAR_MATCH,
        GRAMMAR_NOMATCH,
        NO_INPUT,
        RECORD_START,
        RECORD_END,
        DATA_FETCH,
        SCRIPT_EXEC,
        MARK_REACHED,
        SUBDIALOG_START,
        SUBDIALOG_END,
        TRANSFER,
        SPEAKER_VERIFICATION,
        EVENT_THROWN,
        EVENT_CAUGHT,
        DISCONNECT,
        STATE_ENTER,
        STATE_EXIT,
        STATE_TRANSITION,
        TRANSITION,
        SESSION_TERMINATED
    }
}
