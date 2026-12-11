package net.pilgrim.vxml.parser;

import net.pilgrim.vxml.ast.*;
import org.w3c.dom.*;
import org.xml.sax.InputSource;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.StringReader;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Secure XML parser that transforms VoiceXML 2.0, 2.1, and 3.0
 * (<a href="https://www.w3.org/TR/voicexml30/">W3C VoiceXML 3.0</a>) documents
 * into strongly typed AST nodes.
 * Hardened against XML External Entity (XXE) and external DTD attacks.
 */
public class VxmlParser {

    private static final Set<String> SSML_TAGS = Set.of(
            "speak", "break", "say-as", "emphasis", "prosody", "s", "p", "voice", "sub"
    );

    private final DocumentBuilderFactory factory;

    public VxmlParser() {
        this.factory = DocumentBuilderFactory.newInstance();
        this.factory.setNamespaceAware(true);
        try {
            this.factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            this.factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            this.factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            this.factory.setXIncludeAware(false);
            this.factory.setExpandEntityReferences(false);
        } catch (Exception ignored) {
            // Some parsers may not support all hardening flags
        }
    }

    /**
     * Parses arbitrary XML content into a hardened W3C DOM {@link Document} (used by {@code <data>}).
     */
    public Document parseXmlDom(String xmlContent) throws Exception {
        if (xmlContent == null || xmlContent.isBlank()) {
            throw new IllegalArgumentException("XML content cannot be empty");
        }
        DocumentBuilder builder = factory.newDocumentBuilder();
        return builder.parse(new InputSource(new StringReader(xmlContent)));
    }

    public VxmlDocument parse(String xmlContent) throws Exception {
        if (xmlContent == null || xmlContent.isBlank()) {
            throw new IllegalArgumentException("VoiceXML content cannot be empty");
        }

        DocumentBuilder builder = factory.newDocumentBuilder();
        Document doc = builder.parse(new InputSource(new StringReader(xmlContent)));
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
        String profileAttr = getAttribute(root, "profile", null);
        VxmlProfile profile = VxmlProfile.parse(profileAttr, version);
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
            String tagName = getLocalTagName(el).toLowerCase();

            switch (tagName) {
                case "var" -> documentVars.add(parseVar(el));
                case "property" -> properties.add(parseProperty(el));
                case "data" -> dataElements.add(parseData(el));
                case "script" -> scripts.add(parseScript(el));
                case "form", "dialog" -> forms.add(parseForm(el));
                case "menu" -> forms.add(parseMenu(el).toForm());
                case "state" -> states.add(parseState(el, false));
                case "final" -> states.add(parseState(el, true));
                case "catch" -> catches.add(parseCatch(el, null));
                case "error" -> catches.add(parseCatch(el, "error"));
                case "help" -> catches.add(parseCatch(el, "help"));
                case "noinput" -> catches.add(parseCatch(el, "noinput"));
                case "nomatch" -> catches.add(parseCatch(el, "nomatch"));
            }
        }

        return new VxmlDocument(version, xmlns, profile, documentVars, forms,
                properties, dataElements, scripts, catches, states, initialState);
    }

    private VxmlForm parseForm(Element formEl) {
        String id = getAttribute(formEl, "id", null);
        List<VxmlFormItem> items = new ArrayList<>();
        List<VxmlProperty> properties = new ArrayList<>();
        List<VxmlCatch> catches = new ArrayList<>();

        NodeList children = formEl.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE) continue;
            Element el = (Element) node;
            String tagName = getLocalTagName(el).toLowerCase();

            switch (tagName) {
                case "var" -> items.add(parseVar(el));
                case "property" -> properties.add(parseProperty(el));
                case "data" -> items.add(parseData(el));
                case "script" -> items.add(parseScript(el));
                case "block" -> items.add(parseBlock(el));
                case "field" -> items.add(parseField(el));
                case "record" -> items.add(parseRecord(el));
                case "subdialog" -> items.add(parseSubdialog(el));
                case "transfer" -> items.add(parseTransfer(el));
                case "speaker", "verify" -> items.add(parseSpeaker(el));
                case "catch" -> catches.add(parseCatch(el, null));
                case "error" -> catches.add(parseCatch(el, "error"));
                case "help" -> catches.add(parseCatch(el, "help"));
                case "noinput" -> catches.add(parseCatch(el, "noinput"));
                case "nomatch" -> catches.add(parseCatch(el, "nomatch"));
            }
        }

        return new VxmlForm(id, items, properties, catches);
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
            String tagName = getLocalTagName(el).toLowerCase();

            switch (tagName) {
                case "onentry" -> onEntry.addAll(parseExecutables(el));
                case "onexit" -> onExit.addAll(parseExecutables(el));
                case "transition" -> transitions.add(parseTransition(el));
            }
        }

        return new VxmlState(id, finalState, onEntry, onExit, transitions);
    }

    private VxmlTransition parseTransition(Element trEl) {
        String event = getAttribute(trEl, "event", null);
        String cond = getAttribute(trEl, "cond", null);
        String target = getAttribute(trEl, "target", null);
        List<VxmlExecutable> executables = parseExecutables(trEl);
        return new VxmlTransition(event, cond, target, executables);
    }

    private VxmlMenu parseMenu(Element menuEl) {
        String id = getAttribute(menuEl, "id", null);
        VxmlPrompt prompt = null;
        List<VxmlChoice> choices = new ArrayList<>();

        NodeList children = menuEl.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE) continue;
            Element el = (Element) node;
            String tagName = getLocalTagName(el);

            if ("prompt".equalsIgnoreCase(tagName)) {
                prompt = parsePrompt(el);
            } else if ("choice".equalsIgnoreCase(tagName)) {
                choices.add(parseChoice(el));
            }
        }

        return new VxmlMenu(id, prompt, choices);
    }

    private VxmlBlock parseBlock(Element blockEl) {
        String name = getAttribute(blockEl, "name", null);
        String cond = getAttribute(blockEl, "cond", null);
        List<VxmlExecutable> executables = parseExecutables(blockEl);
        return new VxmlBlock(name, cond, executables);
    }

    private VxmlField parseField(Element fieldEl) {
        String name = getAttribute(fieldEl, "name", "field_" + System.nanoTime());
        String cond = getAttribute(fieldEl, "cond", null);
        String expr = getAttribute(fieldEl, "expr", null);
        String type = getAttribute(fieldEl, "type", null);
        String slot = getAttribute(fieldEl, "slot", null);

        List<VxmlPrompt> prompts = new ArrayList<>();
        List<VxmlGrammar> grammars = new ArrayList<>();
        List<VxmlChoice> choices = new ArrayList<>();
        List<VxmlProperty> properties = new ArrayList<>();
        List<VxmlCatch> catches = new ArrayList<>();
        VxmlFilled filled = null;
        VxmlNoInput noInput = null;
        VxmlNoMatch noMatch = null;

        NodeList children = fieldEl.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE) continue;
            Element el = (Element) node;
            String tagName = getLocalTagName(el).toLowerCase();

            switch (tagName) {
                case "prompt" -> prompts.add(parsePrompt(el));
                case "grammar" -> grammars.add(parseGrammar(el));
                case "choice" -> choices.add(parseChoice(el));
                case "option" -> choices.add(parseOption(el));
                case "property" -> properties.add(parseProperty(el));
                case "filled" -> filled = parseFilled(el);
                case "noinput" -> {
                    noInput = parseNoInput(el);
                    catches.add(parseCatch(el, "noinput"));
                }
                case "nomatch" -> {
                    noMatch = parseNoMatch(el);
                    catches.add(parseCatch(el, "nomatch"));
                }
                case "catch" -> catches.add(parseCatch(el, null));
                case "error" -> catches.add(parseCatch(el, "error"));
                case "help" -> catches.add(parseCatch(el, "help"));
            }
        }

        return new VxmlField(name, cond, expr, type, slot, prompts, grammars, choices,
                filled, noInput, noMatch, properties, catches);
    }

    private VxmlRecord parseRecord(Element recordEl) {
        String name = getAttribute(recordEl, "name", "recording");
        String cond = getAttribute(recordEl, "cond", null);
        String expr = getAttribute(recordEl, "expr", null);
        boolean beep = "true".equalsIgnoreCase(getAttribute(recordEl, "beep", "false"));
        long maxtimeMs = VxmlRecord.parseDuration(getAttribute(recordEl, "maxtime", "30s"), 30_000L);
        long finalsilenceMs = VxmlRecord.parseDuration(getAttribute(recordEl, "finalsilence", "3s"), 3_000L);
        boolean dtmfterm = !"false".equalsIgnoreCase(getAttribute(recordEl, "dtmfterm", "true"));
        String type = getAttribute(recordEl, "type", "audio/x-wav");

        List<VxmlPrompt> prompts = new ArrayList<>();
        VxmlFilled filled = null;
        VxmlNoInput noInput = null;
        List<VxmlCatch> catches = new ArrayList<>();

        NodeList children = recordEl.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE) continue;
            Element el = (Element) node;
            String tagName = getLocalTagName(el).toLowerCase();

            switch (tagName) {
                case "prompt" -> prompts.add(parsePrompt(el));
                case "filled" -> filled = parseFilled(el);
                case "noinput" -> {
                    noInput = parseNoInput(el);
                    catches.add(parseCatch(el, "noinput"));
                }
                case "catch" -> catches.add(parseCatch(el, null));
                case "error" -> catches.add(parseCatch(el, "error"));
            }
        }

        return new VxmlRecord(name, cond, expr, beep, maxtimeMs, finalsilenceMs, dtmfterm, type,
                prompts, filled, noInput, catches);
    }

    private VxmlSubdialog parseSubdialog(Element subEl) {
        String name = getAttribute(subEl, "name", "subdialog_" + System.nanoTime());
        String src = getAttribute(subEl, "src", null);
        String srcExpr = getAttribute(subEl, "srcexpr", null);
        String cond = getAttribute(subEl, "cond", null);
        String expr = getAttribute(subEl, "expr", null);
        String method = getAttribute(subEl, "method", "get");
        List<String> namelist = parseNamelist(getAttribute(subEl, "namelist", null));

        List<VxmlParam> params = new ArrayList<>();
        List<VxmlPrompt> prompts = new ArrayList<>();
        VxmlFilled filled = null;
        List<VxmlCatch> catches = new ArrayList<>();

        NodeList children = subEl.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE) continue;
            Element el = (Element) node;
            String tagName = getLocalTagName(el).toLowerCase();

            switch (tagName) {
                case "param" -> params.add(parseParam(el));
                case "prompt" -> prompts.add(parsePrompt(el));
                case "filled" -> filled = parseFilled(el);
                case "catch" -> catches.add(parseCatch(el, null));
                case "error" -> catches.add(parseCatch(el, "error"));
            }
        }

        return new VxmlSubdialog(name, src, srcExpr, cond, expr, method, namelist, params, prompts, filled, catches);
    }

    private VxmlTransfer parseTransfer(Element trEl) {
        String name = getAttribute(trEl, "name", "transfer");
        String cond = getAttribute(trEl, "cond", null);
        String expr = getAttribute(trEl, "expr", null);
        String dest = getAttribute(trEl, "dest", null);
        String destExpr = getAttribute(trEl, "destexpr", null);
        VxmlTransfer.Type type = VxmlTransfer.Type.parse(
                getAttribute(trEl, "type", null),
                getAttribute(trEl, "bridge", null)
        );
        long connectTimeoutMs = VxmlRecord.parseDuration(getAttribute(trEl, "connecttimeout", "30s"), 30_000L);
        long maxTimeMs = VxmlRecord.parseDuration(getAttribute(trEl, "maxtime", "0"), 0L);
        String transferAudio = getAttribute(trEl, "transferaudio", null);
        String aai = getAttribute(trEl, "aai", null);
        String aaiExpr = getAttribute(trEl, "aaiexpr", null);

        List<VxmlPrompt> prompts = new ArrayList<>();
        VxmlFilled filled = null;
        List<VxmlCatch> catches = new ArrayList<>();

        NodeList children = trEl.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE) continue;
            Element el = (Element) node;
            String tagName = getLocalTagName(el).toLowerCase();

            switch (tagName) {
                case "prompt" -> prompts.add(parsePrompt(el));
                case "filled" -> filled = parseFilled(el);
                case "catch" -> catches.add(parseCatch(el, null));
                case "error" -> catches.add(parseCatch(el, "error"));
            }
        }

        return new VxmlTransfer(name, cond, expr, dest, destExpr, type, connectTimeoutMs, maxTimeMs,
                transferAudio, aai, aaiExpr, prompts, filled, catches);
    }

    private VxmlSpeaker parseSpeaker(Element spEl) {
        String name = getAttribute(spEl, "name", "speaker");
        String cond = getAttribute(spEl, "cond", null);
        String expr = getAttribute(spEl, "expr", null);
        VxmlSpeaker.Mode mode = VxmlSpeaker.Mode.parse(getAttribute(spEl, "mode", "verify"));
        String claimant = getAttribute(spEl, "claimant", null);
        String claimantExpr = getAttribute(spEl, "claimantexpr", null);
        double threshold = getDoubleAttribute(spEl, "threshold", 0.7);
        long maxtimeMs = VxmlRecord.parseDuration(getAttribute(spEl, "maxtime", "10s"), 10_000L);
        boolean beep = "true".equalsIgnoreCase(getAttribute(spEl, "beep", "false"));

        List<VxmlPrompt> prompts = new ArrayList<>();
        VxmlFilled filled = null;
        List<VxmlCatch> catches = new ArrayList<>();

        NodeList children = spEl.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE) continue;
            Element el = (Element) node;
            String tagName = getLocalTagName(el).toLowerCase();

            switch (tagName) {
                case "prompt" -> prompts.add(parsePrompt(el));
                case "filled" -> filled = parseFilled(el);
                case "catch" -> catches.add(parseCatch(el, null));
                case "error" -> catches.add(parseCatch(el, "error"));
            }
        }

        return new VxmlSpeaker(name, cond, expr, mode, claimant, claimantExpr, threshold, maxtimeMs,
                beep, prompts, filled, catches);
    }

    private List<VxmlExecutable> parseExecutables(Element containerEl) {
        List<VxmlExecutable> executables = new ArrayList<>();
        NodeList children = containerEl.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE) continue;
            VxmlExecutable exec = parseExecutable((Element) node);
            if (exec != null) {
                executables.add(exec);
            }
        }
        return executables;
    }

    private VxmlExecutable parseExecutable(Element el) {
        String tagName = getLocalTagName(el).toLowerCase();
        return switch (tagName) {
            case "prompt" -> parsePrompt(el);
            case "audio" -> parseAudio(el);
            case "media" -> parseMediaElement(el);
            case "value" -> parseValue(el);
            case "assign" -> parseAssign(el);
            case "var" -> parseVar(el);
            case "data" -> parseData(el);
            case "script" -> parseScript(el);
            case "foreach" -> parseForEach(el);
            case "goto" -> parseGoto(el);
            case "if" -> parseIf(el);
            case "exit" -> parseExit(el);
            case "disconnect" -> parseDisconnect(el);
            case "return" -> parseReturn(el);
            case "throw" -> parseThrow(el);
            case "send" -> parseSend(el);
            case "raise" -> new VxmlSend(getAttribute(el, "event", null), null, null, null, null, null, null);
            case "cancel" -> new VxmlCancel(getAttribute(el, "sendid", null));
            case "clear" -> parseClear(el);
            case "reprompt" -> new VxmlReprompt();
            default -> null;
        };
    }

    private VxmlSend parseSend(Element sendEl) {
        return new VxmlSend(
                getAttribute(sendEl, "event", null),
                getAttribute(sendEl, "eventexpr", null),
                getAttribute(sendEl, "target", null),
                getAttribute(sendEl, "targettype", getAttribute(sendEl, "type", null)),
                getAttribute(sendEl, "sendid", getAttribute(sendEl, "id", null)),
                getAttribute(sendEl, "delay", null),
                getAttribute(sendEl, "namelist", null)
        );
    }

    private VxmlPrompt parsePrompt(Element promptEl) {
        boolean bargeIn = getBooleanAttribute(promptEl, "bargein", true);
        long timeoutMs = parseTimeout(getAttribute(promptEl, "timeout", "5000"));
        String cond = getAttribute(promptEl, "cond", null);
        int count = getIntAttribute(promptEl, "count", 1);

        List<VxmlPromptContent> contents = parsePromptContents(promptEl);
        return new VxmlPrompt(bargeIn, timeoutMs, cond, count, contents);
    }

    private List<VxmlPromptContent> parsePromptContents(Element containerEl) {
        List<VxmlPromptContent> contents = new ArrayList<>();
        NodeList children = containerEl.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() == Node.TEXT_NODE) {
                String text = node.getTextContent();
                if (text != null && !text.isBlank()) {
                    contents.add(new VxmlTextContent(text));
                }
            } else if (node.getNodeType() == Node.ELEMENT_NODE) {
                Element el = (Element) node;
                String tagName = getLocalTagName(el).toLowerCase();
                switch (tagName) {
                    case "audio" -> contents.add(parseAudio(el));
                    case "value" -> contents.add(parseValue(el));
                    case "mark" -> contents.add(parseMark(el));
                    case "foreach" -> contents.add(parseForEach(el));
                    case "media" -> contents.add(parseMediaElement(el));
                    case "par" -> contents.add(parsePar(el));
                    case "seq" -> contents.add(parseSeq(el));
                    default -> {
                        if (SSML_TAGS.contains(tagName)) {
                            contents.add(parseSsml(el, tagName));
                        }
                    }
                }
            }
        }
        return contents;
    }

    private VxmlAudio parseAudio(Element audioEl) {
        String src = getAttribute(audioEl, "src", null);
        String expr = getAttribute(audioEl, "expr", null);
        String alt = getAttribute(audioEl, "alt", null);
        if (alt == null && audioEl.getTextContent() != null && !audioEl.getTextContent().isBlank()) {
            alt = audioEl.getTextContent().trim();
        }
        return new VxmlAudio(src, expr, alt);
    }

    private VxmlMediaElement parseMediaElement(Element mediaEl) {
        String src = getAttribute(mediaEl, "src", null);
        String srcExpr = getAttribute(mediaEl, "srcexpr", getAttribute(mediaEl, "expr", null));
        String type = getAttribute(mediaEl, "type", null);
        String cond = getAttribute(mediaEl, "cond", null);
        long clipBeginMs = VxmlRecord.parseDuration(getAttribute(mediaEl, "clipBegin", getAttribute(mediaEl, "clipbegin", "0")), 0L);
        String clipEndAttr = getAttribute(mediaEl, "clipEnd", getAttribute(mediaEl, "clipend", null));
        long clipEndMs = clipEndAttr != null ? VxmlRecord.parseDuration(clipEndAttr, -1L) : -1L;
        int repeatCount = getIntAttribute(mediaEl, "repeatCount", getIntAttribute(mediaEl, "repeatcount", 1));
        double speed = getDoubleAttribute(mediaEl, "speed", 1.0);
        double soundLevelDb = parseDbAttribute(getAttribute(mediaEl, "soundLevel", getAttribute(mediaEl, "soundlevel", null)));
        List<VxmlPromptContent> fallbackContents = parsePromptContents(mediaEl);
        return new VxmlMediaElement(src, srcExpr, type, cond, clipBeginMs, clipEndMs, repeatCount, speed, soundLevelDb, fallbackContents);
    }

    private VxmlPar parsePar(Element parEl) {
        String cond = getAttribute(parEl, "cond", null);
        return new VxmlPar(cond, parsePromptContents(parEl));
    }

    private VxmlSeq parseSeq(Element seqEl) {
        String cond = getAttribute(seqEl, "cond", null);
        return new VxmlSeq(cond, parsePromptContents(seqEl));
    }

    private VxmlSsml parseSsml(Element ssmlEl, String tagName) {
        Map<String, String> attrs = new LinkedHashMap<>();
        NamedNodeMap attrMap = ssmlEl.getAttributes();
        if (attrMap != null) {
            for (int i = 0; i < attrMap.getLength(); i++) {
                Node attr = attrMap.item(i);
                attrs.put(attr.getNodeName(), attr.getNodeValue());
            }
        }
        List<VxmlPromptContent> children = parsePromptContents(ssmlEl);
        return new VxmlSsml(tagName, attrs, children);
    }

    private VxmlMark parseMark(Element markEl) {
        String name = getAttribute(markEl, "name", null);
        String nameExpr = getAttribute(markEl, "nameexpr", null);
        return new VxmlMark(name, nameExpr);
    }

    private VxmlForEach parseForEach(Element feEl) {
        String arrayExpr = getAttribute(feEl, "array", "");
        String itemName = getAttribute(feEl, "item", "");
        List<VxmlExecutable> executables = parseExecutables(feEl);
        List<VxmlPromptContent> promptContents = parsePromptContents(feEl);
        return new VxmlForEach(arrayExpr, itemName, executables, promptContents);
    }

    private VxmlProperty parseProperty(Element propEl) {
        String name = getAttribute(propEl, "name", "");
        String value = getAttribute(propEl, "value", "");
        return new VxmlProperty(name, value);
    }

    private VxmlData parseData(Element dataEl) {
        String name = getAttribute(dataEl, "name", "");
        String src = getAttribute(dataEl, "src", null);
        String srcExpr = getAttribute(dataEl, "srcexpr", null);
        String method = getAttribute(dataEl, "method", "get");
        List<String> namelist = parseNamelist(getAttribute(dataEl, "namelist", null));
        String enctype = getAttribute(dataEl, "enctype", null);
        String fetchTimeout = getAttribute(dataEl, "fetchtimeout", null);
        String maxAge = getAttribute(dataEl, "maxage", null);
        String maxStale = getAttribute(dataEl, "maxstale", null);
        String cond = getAttribute(dataEl, "cond", null);
        return new VxmlData(name, src, srcExpr, method, namelist, enctype, fetchTimeout, maxAge, maxStale, cond);
    }

    private VxmlScript parseScript(Element scriptEl) {
        String src = getAttribute(scriptEl, "src", null);
        String srcExpr = getAttribute(scriptEl, "srcexpr", null);
        String inline = scriptEl.getTextContent() != null && !scriptEl.getTextContent().isBlank()
                ? scriptEl.getTextContent().trim()
                : null;
        String charset = getAttribute(scriptEl, "charset", null);
        String fetchTimeout = getAttribute(scriptEl, "fetchtimeout", null);
        String maxAge = getAttribute(scriptEl, "maxage", null);
        String maxStale = getAttribute(scriptEl, "maxstale", null);
        return new VxmlScript(src, srcExpr, inline, charset, fetchTimeout, maxAge, maxStale);
    }

    private VxmlParam parseParam(Element paramEl) {
        String name = getAttribute(paramEl, "name", "");
        String expr = getAttribute(paramEl, "expr", null);
        String value = getAttribute(paramEl, "value", null);
        return new VxmlParam(name, expr, value);
    }

    private VxmlValue parseValue(Element valEl) {
        String expr = getAttribute(valEl, "expr", "");
        return new VxmlValue(expr);
    }

    private VxmlChoice parseChoice(Element choiceEl) {
        String dtmf = getAttribute(choiceEl, "dtmf", null);
        String next = getAttribute(choiceEl, "next", null);
        String expr = getAttribute(choiceEl, "expr", null);
        String event = getAttribute(choiceEl, "event", null);
        String text = choiceEl.getTextContent() != null ? choiceEl.getTextContent().trim() : "";
        return new VxmlChoice(dtmf, next, expr, event, text);
    }

    private VxmlGoto parseGoto(Element gotoEl) {
        String next = getAttribute(gotoEl, "next", null);
        String expr = getAttribute(gotoEl, "expr", null);
        String nextItem = getAttribute(gotoEl, "nextitem", null);
        String exprItem = getAttribute(gotoEl, "expritem", null);
        return new VxmlGoto(next, expr, nextItem, exprItem);
    }

    private VxmlAssign parseAssign(Element assignEl) {
        String name = getAttribute(assignEl, "name", "");
        String expr = getAttribute(assignEl, "expr", null);
        return new VxmlAssign(name, expr);
    }

    private VxmlVar parseVar(Element varEl) {
        String name = getAttribute(varEl, "name", "");
        String expr = getAttribute(varEl, "expr", null);
        return new VxmlVar(name, expr);
    }

    private VxmlIf parseIf(Element ifEl) {
        String cond = getAttribute(ifEl, "cond", "true");
        List<VxmlExecutable> thenExecutables = new ArrayList<>();
        List<VxmlElseIf> elseIfs = new ArrayList<>();
        List<VxmlExecutable> elseExecutables = new ArrayList<>();

        int state = 0; // 0: then, 1: elseif, 2: else
        VxmlElseIf currentElseIf = null;

        NodeList children = ifEl.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE) continue;
            Element el = (Element) node;
            String tagName = getLocalTagName(el);

            if ("elseif".equalsIgnoreCase(tagName)) {
                state = 1;
                String elseIfCond = getAttribute(el, "cond", "true");
                currentElseIf = new VxmlElseIf(elseIfCond, new ArrayList<>());
                elseIfs.add(currentElseIf);
            } else if ("else".equalsIgnoreCase(tagName)) {
                state = 2;
                currentElseIf = null;
            } else {
                VxmlExecutable exec = parseExecutable(el);
                if (exec != null) {
                    if (state == 0) {
                        thenExecutables.add(exec);
                    } else if (state == 1 && currentElseIf != null) {
                        currentElseIf.addExecutable(exec);
                    } else if (state == 2) {
                        elseExecutables.add(exec);
                    }
                }
            }
        }

        return new VxmlIf(cond, thenExecutables, elseIfs, elseExecutables);
    }

    private VxmlFilled parseFilled(Element filledEl) {
        String mode = getAttribute(filledEl, "mode", "all");
        List<String> namelist = parseNamelist(getAttribute(filledEl, "namelist", null));
        List<VxmlExecutable> executables = parseExecutables(filledEl);
        return new VxmlFilled(mode, namelist, executables);
    }

    private VxmlCatch parseCatch(Element catchEl, String implicitEvent) {
        String eventAttr = implicitEvent != null ? implicitEvent : getAttribute(catchEl, "event", null);
        List<String> events = parseNamelist(eventAttr);
        int count = getIntAttribute(catchEl, "count", 1);
        String cond = getAttribute(catchEl, "cond", null);
        List<VxmlExecutable> executables = parseExecutables(catchEl);
        return new VxmlCatch(events, count, cond, executables);
    }

    private VxmlThrow parseThrow(Element throwEl) {
        String event = getAttribute(throwEl, "event", null);
        String eventExpr = getAttribute(throwEl, "eventexpr", null);
        String message = getAttribute(throwEl, "message", null);
        String messageExpr = getAttribute(throwEl, "messageexpr", null);
        return new VxmlThrow(event, eventExpr, message, messageExpr);
    }

    private VxmlDisconnect parseDisconnect(Element discEl) {
        List<String> namelist = parseNamelist(getAttribute(discEl, "namelist", null));
        return new VxmlDisconnect(namelist);
    }

    private VxmlReturn parseReturn(Element retEl) {
        List<String> namelist = parseNamelist(getAttribute(retEl, "namelist", null));
        String event = getAttribute(retEl, "event", null);
        String eventExpr = getAttribute(retEl, "eventexpr", null);
        String message = getAttribute(retEl, "message", null);
        String messageExpr = getAttribute(retEl, "messageexpr", null);
        return new VxmlReturn(namelist, event, eventExpr, message, messageExpr);
    }

    private VxmlNoInput parseNoInput(Element noInputEl) {
        int count = getIntAttribute(noInputEl, "count", 1);
        List<VxmlExecutable> executables = parseExecutables(noInputEl);
        return new VxmlNoInput(count, executables);
    }

    private VxmlNoMatch parseNoMatch(Element noMatchEl) {
        int count = getIntAttribute(noMatchEl, "count", 1);
        List<VxmlExecutable> executables = parseExecutables(noMatchEl);
        return new VxmlNoMatch(count, executables);
    }

    private VxmlExit parseExit(Element exitEl) {
        String expr = getAttribute(exitEl, "expr", null);
        String namelist = getAttribute(exitEl, "namelist", null);
        return new VxmlExit(expr, namelist);
    }

    private VxmlClear parseClear(Element clearEl) {
        List<String> namelist = parseNamelist(getAttribute(clearEl, "namelist", null));
        return new VxmlClear(namelist);
    }

    private VxmlChoice parseOption(Element optionEl) {
        String dtmf = getAttribute(optionEl, "dtmf", null);
        String value = getAttribute(optionEl, "value", null);
        String text = optionEl.getTextContent() != null ? optionEl.getTextContent().trim() : "";
        if (value == null || value.isBlank()) {
            value = text;
        }
        if (dtmf == null && !value.isBlank() && Character.isDigit(value.charAt(0))) {
            dtmf = value;
        }
        return new VxmlChoice(dtmf, null, null, null, value);
    }

    private VxmlGrammar parseGrammar(Element grammarEl) {
        String mode = getAttribute(grammarEl, "mode", null);
        String type = getAttribute(grammarEl, "type", null);
        String src = getAttribute(grammarEl, "src", null);
        String srcExpr = getAttribute(grammarEl, "srcexpr", null);
        String root = getAttribute(grammarEl, "root", null);
        String xmlLang = getAttribute(grammarEl, "xml:lang", getAttribute(grammarEl, "lang", null));
        String version = getAttribute(grammarEl, "version", null);
        double weight = getDoubleAttribute(grammarEl, "weight", 1.0);
        String fetchTimeout = getAttribute(grammarEl, "fetchtimeout", null);
        String fetchHint = getAttribute(grammarEl, "fetchhint", null);
        String maxAge = getAttribute(grammarEl, "maxage", null);
        String maxStale = getAttribute(grammarEl, "maxstale", null);
        boolean externalGrammarEl = false;

        // VoiceXML 3.0 (§6.3 External Grammar Module): <grammar><externalgrammar src="..." srcexpr="..."/></grammar>
        Element extEl = findFirstChildElement(grammarEl, "externalgrammar");
        if (extEl != null) {
            externalGrammarEl = true;
            if (src == null) src = getAttribute(extEl, "src", null);
            if (srcExpr == null) srcExpr = getAttribute(extEl, "srcexpr", null);
            if (type == null) type = getAttribute(extEl, "type", null);
            if (fetchTimeout == null) fetchTimeout = getAttribute(extEl, "fetchtimeout", null);
            if (fetchHint == null) fetchHint = getAttribute(extEl, "fetchhint", null);
            if (maxAge == null) maxAge = getAttribute(extEl, "maxage", null);
            if (maxStale == null) maxStale = getAttribute(extEl, "maxstale", null);
            return new VxmlGrammar(mode, type, src, srcExpr, null, root, xmlLang, version,
                    weight, fetchTimeout, fetchHint, maxAge, maxStale, externalGrammarEl);
        }

        // VoiceXML 3.0 (§6.2 Inline SRGS Grammar Module): nested <grammar xmlns="http://www.w3.org/2001/06/grammar">
        Element nestedSrgs = findFirstChildElement(grammarEl, "grammar");
        String inline = null;
        if (nestedSrgs != null) {
            inline = serializeElement(nestedSrgs);
        } else if (hasChildElements(grammarEl)) {
            inline = serializeElement(grammarEl);
        } else if (grammarEl.getTextContent() != null && !grammarEl.getTextContent().isBlank()) {
            inline = grammarEl.getTextContent().trim();
        }
        return new VxmlGrammar(mode, type, src, srcExpr, inline, root, xmlLang, version,
                weight, fetchTimeout, fetchHint, maxAge, maxStale, externalGrammarEl);
    }

    private Element findFirstChildElement(Element parent, String localName) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (n.getNodeType() == Node.ELEMENT_NODE) {
                Element el = (Element) n;
                if (localName.equalsIgnoreCase(getLocalTagName(el))) {
                    return el;
                }
            }
        }
        return null;
    }

    private List<String> parseNamelist(String str) {
        if (str == null || str.isBlank()) {
            return List.of();
        }
        return Arrays.stream(str.trim().split("\\s+"))
                .filter(s -> !s.isBlank())
                .toList();
    }

    private boolean hasChildElements(Element el) {
        NodeList children = el.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            if (children.item(i).getNodeType() == Node.ELEMENT_NODE) {
                return true;
            }
        }
        return false;
    }

    private String serializeElement(Element element) {
        try {
            Transformer transformer = TransformerFactory.newInstance().newTransformer();
            transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes");
            StringWriter writer = new StringWriter();
            transformer.transform(new DOMSource(element), new StreamResult(writer));
            return writer.toString().trim();
        } catch (Exception e) {
            return element.getTextContent();
        }
    }

    private String getLocalTagName(Element el) {
        String name = el.getLocalName();
        return name != null ? name : el.getNodeName();
    }

    private String getAttribute(Element el, String name, String defaultValue) {
        if (el.hasAttribute(name)) {
            String val = el.getAttribute(name);
            return val != null ? val.trim() : defaultValue;
        }
        return defaultValue;
    }

    private boolean getBooleanAttribute(Element el, String name, boolean defaultValue) {
        if (el.hasAttribute(name)) {
            return Boolean.parseBoolean(el.getAttribute(name).trim());
        }
        return defaultValue;
    }

    private int getIntAttribute(Element el, String name, int defaultValue) {
        if (el.hasAttribute(name)) {
            try {
                return Integer.parseInt(el.getAttribute(name).trim());
            } catch (NumberFormatException ignored) {}
        }
        return defaultValue;
    }

    private double getDoubleAttribute(Element el, String name, double defaultValue) {
        if (el.hasAttribute(name)) {
            try {
                return Double.parseDouble(el.getAttribute(name).trim());
            } catch (NumberFormatException ignored) {}
        }
        return defaultValue;
    }

    private double parseDbAttribute(String val) {
        if (val == null || val.isBlank()) {
            return 0.0;
        }
        String clean = val.trim().toLowerCase();
        if (clean.endsWith("db")) {
            clean = clean.substring(0, clean.length() - 2).trim();
        }
        try {
            return Double.parseDouble(clean);
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }

    private long parseTimeout(String timeoutStr) {
        if (timeoutStr == null || timeoutStr.isBlank()) {
            return 5000L;
        }
        String clean = timeoutStr.trim().toLowerCase();
        try {
            if (clean.endsWith("ms")) {
                return Long.parseLong(clean.substring(0, clean.length() - 2).trim());
            } else if (clean.endsWith("s")) {
                double secs = Double.parseDouble(clean.substring(0, clean.length() - 1).trim());
                return (long) (secs * 1000);
            } else {
                return Long.parseLong(clean);
            }
        } catch (NumberFormatException ignored) {
            return 5000L;
        }
    }
}
