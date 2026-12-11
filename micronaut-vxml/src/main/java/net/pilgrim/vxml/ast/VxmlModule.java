package net.pilgrim.vxml.ast;

/**
 * Functional modules defined by the W3C VoiceXML 3.0 modular architecture
 * (<a href="https://www.w3.org/TR/voicexml30/">W3C VoiceXML 3.0 Section 6</a>).
 */
public enum VxmlModule {
    GRAMMAR,
    INLINE_SRGS,
    EXTERNAL_GRAMMAR,
    PROMPT,
    BUILTIN_SSML,
    MEDIA,
    PARSEQ,
    FOREACH,
    FORM,
    FIELD,
    BUILTIN_GRAMMAR,
    DATA,
    RECORD,
    TRANSFER,
    SPEAKER_VERIFICATION,
    STATE_FLOW
}
