package net.pilgrim.vxml.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Root VoiceXML document node ({@code <vxml version="2.1">} or VoiceXML 3.0 {@code <voicexml version="3.0">}).
 */
public class VxmlDocument implements VxmlNode {

    private final String version;
    private final String xmlns;
    private final VxmlProfile profile;
    private final List<VxmlVar> vars;
    private final List<VxmlForm> forms;
    private final List<VxmlProperty> properties;
    private final List<VxmlData> dataElements;
    private final List<VxmlScript> scripts;
    private final List<VxmlCatch> catches;
    private final List<VxmlState> states;
    private final String initialState;

    public VxmlDocument(String version, String xmlns, List<VxmlVar> vars, List<VxmlForm> forms) {
        this(version, xmlns, VxmlProfile.parse(null, version), vars, forms,
                List.of(), List.of(), List.of(), List.of(), List.of(), null);
    }

    public VxmlDocument(String version,
                        String xmlns,
                        VxmlProfile profile,
                        List<VxmlVar> vars,
                        List<VxmlForm> forms,
                        List<VxmlProperty> properties,
                        List<VxmlData> dataElements,
                        List<VxmlScript> scripts,
                        List<VxmlCatch> catches,
                        List<VxmlState> states,
                        String initialState) {
        this.version = version != null ? version.trim() : "2.1";
        this.xmlns = xmlns != null ? xmlns.trim() : null;
        this.profile = profile != null ? profile : VxmlProfile.parse(null, this.version);
        this.vars = vars != null ? new ArrayList<>(vars) : new ArrayList<>();
        this.forms = forms != null ? new ArrayList<>(forms) : new ArrayList<>();
        this.properties = properties != null ? new ArrayList<>(properties) : new ArrayList<>();
        this.dataElements = dataElements != null ? new ArrayList<>(dataElements) : new ArrayList<>();
        this.scripts = scripts != null ? new ArrayList<>(scripts) : new ArrayList<>();
        this.catches = catches != null ? new ArrayList<>(catches) : new ArrayList<>();
        this.states = states != null ? new ArrayList<>(states) : new ArrayList<>();
        this.initialState = initialState != null ? initialState.trim() : null;
    }

    public String getVersion() {
        return version;
    }

    public String getXmlns() {
        return xmlns;
    }

    public VxmlProfile getProfile() {
        return profile;
    }

    public boolean isVoiceXml30() {
        return version.startsWith("3")
                || (xmlns != null && (xmlns.contains("voicexml30") || xmlns.contains("vxml30")));
    }

    public List<VxmlVar> getVars() {
        return Collections.unmodifiableList(vars);
    }

    public List<VxmlForm> getForms() {
        return Collections.unmodifiableList(forms);
    }

    public List<VxmlProperty> getProperties() {
        return Collections.unmodifiableList(properties);
    }

    public List<VxmlData> getDataElements() {
        return Collections.unmodifiableList(dataElements);
    }

    public List<VxmlScript> getScripts() {
        return Collections.unmodifiableList(scripts);
    }

    public List<VxmlCatch> getCatches() {
        return Collections.unmodifiableList(catches);
    }

    public List<VxmlState> getStates() {
        return Collections.unmodifiableList(states);
    }

    public String getInitialState() {
        return initialState;
    }

    public Optional<VxmlState> findState(String id) {
        if (id == null || id.isBlank()) {
            return states.isEmpty() ? Optional.empty() : Optional.of(states.get(0));
        }
        String cleanId = id.trim().startsWith("#") ? id.trim().substring(1) : id.trim();
        for (VxmlState state : states) {
            if (cleanId.equals(state.getId())) {
                return Optional.of(state);
            }
        }
        return Optional.empty();
    }

    public Optional<VxmlState> getFirstState() {
        if (initialState != null && !initialState.isBlank()) {
            Optional<VxmlState> init = findState(initialState);
            if (init.isPresent()) {
                return init;
            }
        }
        return states.isEmpty() ? Optional.empty() : Optional.of(states.get(0));
    }

    /**
     * Resolves a form by ID. If id starts with '#', the prefix is stripped.
     * If id is null, empty, or "#", returns the first form if present.
     */
    public Optional<VxmlForm> findForm(String id) {
        if (id == null || id.isBlank() || id.trim().equals("#")) {
            return forms.isEmpty() ? Optional.empty() : Optional.of(forms.get(0));
        }
        String cleanId = id.trim().startsWith("#") ? id.trim().substring(1) : id.trim();
        for (VxmlForm form : forms) {
            if (cleanId.equals(form.getId())) {
                return Optional.of(form);
            }
        }
        return Optional.empty();
    }

    public Optional<VxmlForm> getFirstForm() {
        return forms.isEmpty() ? Optional.empty() : Optional.of(forms.get(0));
    }

    @Override
    public String toString() {
        return "VxmlDocument{version='" + version + "', vars=" + vars + ", forms=" + forms + '}';
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VxmlDocument that)) return false;
        return Objects.equals(version, that.version) && Objects.equals(xmlns, that.xmlns) && Objects.equals(vars, that.vars) && Objects.equals(forms, that.forms);
    }

    @Override
    public int hashCode() {
        return Objects.hash(version, xmlns, vars, forms);
    }
}
