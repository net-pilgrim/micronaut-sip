package net.pilgrim.vxml.parser;

import net.pilgrim.vxml.ast.*;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.util.ArrayList;
import java.util.List;

import static net.pilgrim.vxml.parser.VxmlDomUtils.*;

/**
 * Secure XML parser that transforms VoiceXML 2.0, 2.1, and 3.0
 * (<a href="https://www.w3.org/TR/voicexml30/">W3C VoiceXML 3.0</a>) documents
 * into strongly typed AST nodes.
 * Hardened against XML External Entity (XXE) and external DTD attacks.
 */
public class VxmlParser {

    private final VxmlExecutableParser executableParser;
    private final VxmlFormItemParser formItemParser;

    public VxmlParser() {
        VxmlPromptParser promptParser = new VxmlPromptParser();
        this.executableParser = new VxmlExecutableParser(promptParser);
        promptParser.setExecutableParser(this.executableParser);
        this.formItemParser = new VxmlFormItemParser(promptParser, this.executableParser);
    }

    /**
     * Parses arbitrary XML content into a hardened W3C DOM {@link Document} (used by {@code <data>}).
     */
    public Document parseXmlDom(String xmlContent) throws Exception {
        if (xmlContent == null || xmlContent.isBlank()) {
            throw new IllegalArgumentException("XML content cannot be empty");
        }
        return parseHardenedDom(xmlContent);
    }

    public VxmlDocument parse(String xmlContent) throws Exception {
        if (xmlContent == null || xmlContent.isBlank()) {
            throw new IllegalArgumentException("VoiceXML content cannot be empty");
        }

        Document doc = parseHardenedDom(xmlContent);
        Element root = doc.getDocumentElement();
        String rootName = getLocalTagName(root);

        if (!"vxml".equalsIgnoreCase(rootName) && !"voicexml".equalsIgnoreCase(rootName)) {
            throw new IllegalArgumentException("Root element must be <vxml> or <voicexml>, found: <" + root.getNodeName() + ">");
        }

        String defaultVersion = "voicexml".equalsIgnoreCase(rootName) ? "3.0" : "2.1";
        String version = getAttribute(root, "version", defaultVersion);
        String xmlns = root.getNamespaceURI();
        if (xmlns == null || xmlns.isBlank()) {
            xmlns = getAttribute(root, "xmlns", null);
        }
        VxmlProfile profile = VxmlProfile.parse(getAttribute(root, "profile", null), version);
        String initialState = getAttribute(root, "initial", null);

        List<VxmlVar> documentVars = new ArrayList<>();
        List<VxmlForm> forms = new ArrayList<>();
        List<VxmlProperty> properties = new ArrayList<>();
        List<VxmlData> dataElements = new ArrayList<>();
        List<VxmlScript> scripts = new ArrayList<>();
        List<VxmlCatch> catches = new ArrayList<>();
        List<VxmlState> states = new ArrayList<>();

        NodeList children = root.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE) continue;
            Element el = (Element) node;
            switch (getLocalTagName(el).toLowerCase()) {
                case "var" -> documentVars.add(executableParser.parseVar(el));
                case "property" -> properties.add(executableParser.parseProperty(el));
                case "data" -> dataElements.add(executableParser.parseData(el));
                case "script" -> scripts.add(executableParser.parseScript(el));
                case "form", "dialog" -> forms.add(formItemParser.parseForm(el));
                case "menu" -> forms.add(formItemParser.parseMenu(el).toForm());
                case "state" -> states.add(parseState(el, false));
                case "final" -> states.add(parseState(el, true));
                case "catch" -> catches.add(executableParser.parseCatch(el, null));
                case "error" -> catches.add(executableParser.parseCatch(el, "error"));
                case "help" -> catches.add(executableParser.parseCatch(el, "help"));
                case "noinput" -> catches.add(executableParser.parseCatch(el, "noinput"));
                case "nomatch" -> catches.add(executableParser.parseCatch(el, "nomatch"));
            }
        }

        return new VxmlDocument(version, xmlns, profile, documentVars, forms,
                properties, dataElements, scripts, catches, states, initialState);
    }

    private VxmlState parseState(Element stateEl, boolean finalState) {
        String id = getAttribute(stateEl, "id", "state_" + System.nanoTime());
        List<VxmlExecutable> onEntry = new ArrayList<>();
        List<VxmlExecutable> onExit = new ArrayList<>();
        List<VxmlTransition> transitions = new ArrayList<>();

        NodeList children = stateEl.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE) continue;
            Element el = (Element) node;
            switch (getLocalTagName(el).toLowerCase()) {
                case "onentry" -> onEntry.addAll(executableParser.parseExecutables(el));
                case "onexit" -> onExit.addAll(executableParser.parseExecutables(el));
                case "transition" -> transitions.add(new VxmlTransition(
                        getAttribute(el, "event", null),
                        getAttribute(el, "cond", null),
                        getAttribute(el, "target", null),
                        executableParser.parseExecutables(el)
                ));
            }
        }
        return new VxmlState(id, finalState, onEntry, onExit, transitions);
    }
}
