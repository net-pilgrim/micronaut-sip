package net.pilgrim.vxml.parser;

import net.pilgrim.vxml.ast.*;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.util.ArrayList;
import java.util.List;

import static net.pilgrim.vxml.parser.VxmlDomUtils.*;

/**
 * Parses VoiceXML form containers ({@code <form>}, {@code <dialog>}, {@code <menu>}) and
 * form items ({@code <block>}, {@code <field>}, {@code <record>}, {@code <subdialog>},
 * {@code <transfer>}, {@code <speaker>}, {@code <grammar>}, {@code <choice>}, {@code <option>}).
 */
final class VxmlFormItemParser {

    private final VxmlPromptParser promptParser;
    private final VxmlExecutableParser execParser;

    VxmlFormItemParser(VxmlPromptParser promptParser, VxmlExecutableParser execParser) {
        this.promptParser = promptParser;
        this.execParser = execParser;
    }

    VxmlForm parseForm(Element formEl) {
        String id = getAttribute(formEl, "id", null);
        List<VxmlFormItem> items = new ArrayList<>();
        List<VxmlProperty> properties = new ArrayList<>();
        List<VxmlCatch> catches = new ArrayList<>();

        NodeList children = formEl.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE) continue;
            Element el = (Element) node;
            switch (getLocalTagName(el).toLowerCase()) {
                case "var" -> items.add(execParser.parseVar(el));
                case "property" -> properties.add(execParser.parseProperty(el));
                case "data" -> items.add(execParser.parseData(el));
                case "script" -> items.add(execParser.parseScript(el));
                case "block" -> items.add(parseBlock(el));
                case "field" -> items.add(parseField(el));
                case "record" -> items.add(parseRecord(el));
                case "subdialog" -> items.add(parseSubdialog(el));
                case "transfer" -> items.add(parseTransfer(el));
                case "speaker", "verify" -> items.add(parseSpeaker(el));
                case "catch" -> catches.add(execParser.parseCatch(el, null));
                case "error" -> catches.add(execParser.parseCatch(el, "error"));
                case "help" -> catches.add(execParser.parseCatch(el, "help"));
                case "noinput" -> catches.add(execParser.parseCatch(el, "noinput"));
                case "nomatch" -> catches.add(execParser.parseCatch(el, "nomatch"));
            }
        }
        return new VxmlForm(id, items, properties, catches);
    }

    VxmlMenu parseMenu(Element menuEl) {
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
                prompt = promptParser.parsePrompt(el);
            } else if ("choice".equalsIgnoreCase(tagName)) {
                choices.add(parseChoice(el));
            }
        }
        return new VxmlMenu(id, prompt, choices);
    }

    private VxmlBlock parseBlock(Element blockEl) {
        return new VxmlBlock(
                getAttribute(blockEl, "name", null),
                getAttribute(blockEl, "cond", null),
                execParser.parseExecutables(blockEl)
        );
    }

    private VxmlField parseField(Element fieldEl) {
        String name = getAttribute(fieldEl, "name", "field_" + System.nanoTime());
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
            switch (getLocalTagName(el).toLowerCase()) {
                case "prompt" -> prompts.add(promptParser.parsePrompt(el));
                case "grammar" -> grammars.add(parseGrammar(el));
                case "choice" -> choices.add(parseChoice(el));
                case "option" -> choices.add(parseOption(el));
                case "property" -> properties.add(execParser.parseProperty(el));
                case "filled" -> filled = execParser.parseFilled(el);
                case "noinput" -> {
                    noInput = execParser.parseNoInput(el);
                    catches.add(execParser.parseCatch(el, "noinput"));
                }
                case "nomatch" -> {
                    noMatch = execParser.parseNoMatch(el);
                    catches.add(execParser.parseCatch(el, "nomatch"));
                }
                case "catch" -> catches.add(execParser.parseCatch(el, null));
                case "error" -> catches.add(execParser.parseCatch(el, "error"));
                case "help" -> catches.add(execParser.parseCatch(el, "help"));
            }
        }

        return new VxmlField(
                name,
                getAttribute(fieldEl, "cond", null),
                getAttribute(fieldEl, "expr", null),
                getAttribute(fieldEl, "type", null),
                getAttribute(fieldEl, "slot", null),
                prompts, grammars, choices, filled, noInput, noMatch, properties, catches
        );
    }

    private VxmlRecord parseRecord(Element recordEl) {
        List<VxmlPrompt> prompts = new ArrayList<>();
        VxmlFilled filled = null;
        VxmlNoInput noInput = null;
        List<VxmlCatch> catches = new ArrayList<>();

        NodeList children = recordEl.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE) continue;
            Element el = (Element) node;
            switch (getLocalTagName(el).toLowerCase()) {
                case "prompt" -> prompts.add(promptParser.parsePrompt(el));
                case "filled" -> filled = execParser.parseFilled(el);
                case "noinput" -> {
                    noInput = execParser.parseNoInput(el);
                    catches.add(execParser.parseCatch(el, "noinput"));
                }
                case "catch" -> catches.add(execParser.parseCatch(el, null));
                case "error" -> catches.add(execParser.parseCatch(el, "error"));
            }
        }

        return new VxmlRecord(
                getAttribute(recordEl, "name", "recording"),
                getAttribute(recordEl, "cond", null),
                getAttribute(recordEl, "expr", null),
                "true".equalsIgnoreCase(getAttribute(recordEl, "beep", "false")),
                VxmlRecord.parseDuration(getAttribute(recordEl, "maxtime", "30s"), 30_000L),
                VxmlRecord.parseDuration(getAttribute(recordEl, "finalsilence", "3s"), 3_000L),
                !"false".equalsIgnoreCase(getAttribute(recordEl, "dtmfterm", "true")),
                getAttribute(recordEl, "type", "audio/x-wav"),
                prompts, filled, noInput, catches
        );
    }

    private VxmlSubdialog parseSubdialog(Element subEl) {
        List<VxmlParam> params = new ArrayList<>();
        List<VxmlPrompt> prompts = new ArrayList<>();
        VxmlFilled filled = null;
        List<VxmlCatch> catches = new ArrayList<>();

        NodeList children = subEl.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE) continue;
            Element el = (Element) node;
            switch (getLocalTagName(el).toLowerCase()) {
                case "param" -> params.add(execParser.parseParam(el));
                case "prompt" -> prompts.add(promptParser.parsePrompt(el));
                case "filled" -> filled = execParser.parseFilled(el);
                case "catch" -> catches.add(execParser.parseCatch(el, null));
                case "error" -> catches.add(execParser.parseCatch(el, "error"));
            }
        }

        return new VxmlSubdialog(
                getAttribute(subEl, "name", "subdialog_" + System.nanoTime()),
                getAttribute(subEl, "src", null),
                getAttribute(subEl, "srcexpr", null),
                getAttribute(subEl, "cond", null),
                getAttribute(subEl, "expr", null),
                getAttribute(subEl, "method", "get"),
                parseNamelist(getAttribute(subEl, "namelist", null)),
                params, prompts, filled, catches
        );
    }

    private VxmlTransfer parseTransfer(Element trEl) {
        List<VxmlPrompt> prompts = new ArrayList<>();
        VxmlFilled filled = null;
        List<VxmlCatch> catches = new ArrayList<>();

        NodeList children = trEl.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE) continue;
            Element el = (Element) node;
            switch (getLocalTagName(el).toLowerCase()) {
                case "prompt" -> prompts.add(promptParser.parsePrompt(el));
                case "filled" -> filled = execParser.parseFilled(el);
                case "catch" -> catches.add(execParser.parseCatch(el, null));
                case "error" -> catches.add(execParser.parseCatch(el, "error"));
            }
        }

        return new VxmlTransfer(
                getAttribute(trEl, "name", "transfer"),
                getAttribute(trEl, "cond", null),
                getAttribute(trEl, "expr", null),
                getAttribute(trEl, "dest", null),
                getAttribute(trEl, "destexpr", null),
                VxmlTransfer.Type.parse(getAttribute(trEl, "type", null), getAttribute(trEl, "bridge", null)),
                VxmlRecord.parseDuration(getAttribute(trEl, "connecttimeout", "30s"), 30_000L),
                VxmlRecord.parseDuration(getAttribute(trEl, "maxtime", "0"), 0L),
                getAttribute(trEl, "transferaudio", null),
                getAttribute(trEl, "aai", null),
                getAttribute(trEl, "aaiexpr", null),
                prompts, filled, catches
        );
    }

    private VxmlSpeaker parseSpeaker(Element spEl) {
        List<VxmlPrompt> prompts = new ArrayList<>();
        VxmlFilled filled = null;
        List<VxmlCatch> catches = new ArrayList<>();

        NodeList children = spEl.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE) continue;
            Element el = (Element) node;
            switch (getLocalTagName(el).toLowerCase()) {
                case "prompt" -> prompts.add(promptParser.parsePrompt(el));
                case "filled" -> filled = execParser.parseFilled(el);
                case "catch" -> catches.add(execParser.parseCatch(el, null));
                case "error" -> catches.add(execParser.parseCatch(el, "error"));
            }
        }

        return new VxmlSpeaker(
                getAttribute(spEl, "name", "speaker"),
                getAttribute(spEl, "cond", null),
                getAttribute(spEl, "expr", null),
                VxmlSpeaker.Mode.parse(getAttribute(spEl, "mode", "verify")),
                getAttribute(spEl, "claimant", null),
                getAttribute(spEl, "claimantexpr", null),
                getDoubleAttribute(spEl, "threshold", 0.7),
                VxmlRecord.parseDuration(getAttribute(spEl, "maxtime", "10s"), 10_000L),
                "true".equalsIgnoreCase(getAttribute(spEl, "beep", "false")),
                prompts, filled, catches
        );
    }

    private VxmlChoice parseChoice(Element choiceEl) {
        String text = choiceEl.getTextContent() != null ? choiceEl.getTextContent().trim() : "";
        return new VxmlChoice(
                getAttribute(choiceEl, "dtmf", null),
                getAttribute(choiceEl, "next", null),
                getAttribute(choiceEl, "expr", null),
                getAttribute(choiceEl, "event", null),
                text
        );
    }

    private VxmlChoice parseOption(Element optionEl) {
        String dtmf = getAttribute(optionEl, "dtmf", null);
        String value = getAttribute(optionEl, "value", null);
        String text = optionEl.getTextContent() != null ? optionEl.getTextContent().trim() : "";
        if (value == null || value.isBlank()) value = text;
        if (dtmf == null && !value.isBlank() && Character.isDigit(value.charAt(0))) dtmf = value;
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

        Element extEl = findFirstChildElement(grammarEl, "externalgrammar");
        if (extEl != null) {
            if (src == null) src = getAttribute(extEl, "src", null);
            if (srcExpr == null) srcExpr = getAttribute(extEl, "srcexpr", null);
            if (type == null) type = getAttribute(extEl, "type", null);
            if (fetchTimeout == null) fetchTimeout = getAttribute(extEl, "fetchtimeout", null);
            if (fetchHint == null) fetchHint = getAttribute(extEl, "fetchhint", null);
            if (maxAge == null) maxAge = getAttribute(extEl, "maxage", null);
            if (maxStale == null) maxStale = getAttribute(extEl, "maxstale", null);
            return new VxmlGrammar(mode, type, src, srcExpr, null, root, xmlLang, version,
                    weight, fetchTimeout, fetchHint, maxAge, maxStale, true);
        }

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
                weight, fetchTimeout, fetchHint, maxAge, maxStale, false);
    }
}
