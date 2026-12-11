package net.pilgrim.vxml.ast;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * Language profiles defined by the W3C VoiceXML 3.0 specification
 * (<a href="https://www.w3.org/TR/voicexml30/">W3C VoiceXML 3.0 Section 7</a>).
 */
public enum VxmlProfile {

    /**
     * VoiceXML 2.1 / Legacy Profile (Section 7.1): backwards-compatible dialog and FIA modules.
     */
    LEGACY(EnumSet.of(
            VxmlModule.GRAMMAR,
            VxmlModule.INLINE_SRGS,
            VxmlModule.EXTERNAL_GRAMMAR,
            VxmlModule.PROMPT,
            VxmlModule.BUILTIN_SSML,
            VxmlModule.FOREACH,
            VxmlModule.FORM,
            VxmlModule.FIELD,
            VxmlModule.BUILTIN_GRAMMAR,
            VxmlModule.DATA,
            VxmlModule.RECORD,
            VxmlModule.TRANSFER
    )),

    /**
     * Basic Media Server Profile (Section 7.2): lightweight presentation, media, parseq, and input modules.
     */
    BASIC(EnumSet.of(
            VxmlModule.GRAMMAR,
            VxmlModule.INLINE_SRGS,
            VxmlModule.EXTERNAL_GRAMMAR,
            VxmlModule.PROMPT,
            VxmlModule.BUILTIN_SSML,
            VxmlModule.MEDIA,
            VxmlModule.PARSEQ,
            VxmlModule.FOREACH,
            VxmlModule.RECORD
    )),

    /**
     * Maximal Profile: all VoiceXML 3.0 modules including DFP State Flow and Speaker Verification.
     */
    MAXIMAL(EnumSet.allOf(VxmlModule.class));

    private final Set<VxmlModule> modules;

    VxmlProfile(Set<VxmlModule> modules) {
        this.modules = Collections.unmodifiableSet(modules);
    }

    public Set<VxmlModule> getModules() {
        return modules;
    }

    public boolean supports(VxmlModule module) {
        return modules.contains(module);
    }

    public static VxmlProfile parse(String profileAttr, String version) {
        if (profileAttr != null && !profileAttr.isBlank()) {
            return switch (profileAttr.trim().toLowerCase()) {
                case "legacy", "voicexml21", "vxml21", "2.1" -> LEGACY;
                case "basic", "media" -> BASIC;
                case "maximal", "full", "3.0" -> MAXIMAL;
                default -> MAXIMAL;
            };
        }
        if (version != null && version.trim().startsWith("3")) {
            return MAXIMAL;
        }
        return LEGACY;
    }
}
