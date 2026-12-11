package net.pilgrim.vxml.parser;

import net.pilgrim.vxml.ast.*;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.util.ArrayList;
import java.util.List;

import static net.pilgrim.vxml.parser.VxmlDomUtils.*;

/**
 * Parses VoiceXML executable content, control-flow ({@code <if>}, {@code <goto>}, {@code <exit>},
 * {@code <throw>}, {@code <send>}, {@code <cancel>}), event handlers ({@code <catch>},
 * {@code <filled>}, {@code <noinput>}, {@code <nomatch>}), and data/script/variable declarations.
 */
final class VxmlExecutableParser {

    private final VxmlPromptParser promptParser;

    VxmlExecutableParser(VxmlPromptParser promptParser) {
        this.promptParser = promptParser;
    }

    List<VxmlExecutable> parseExecutables(Element containerEl) {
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

    VxmlExecutable parseExecutable(Element el) {
        String tagName = getLocalTagName(el).toLowerCase();
        return switch (tagName) {
            case "prompt" -> promptParser.parsePrompt(el);
            case "audio" -> promptParser.parseAudio(el);
            case "media" -> promptParser.parseMediaElement(el);
            case "value" -> promptParser.parseValue(el);
            case "assign" -> parseAssign(el);
            case "var" -> parseVar(el);
            case "data" -> parseData(el);
            case "script" -> parseScript(el);
            case "foreach" -> promptParser.parseForEach(el);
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

    VxmlProperty parseProperty(Element propEl) {
        return new VxmlProperty(getAttribute(propEl, "name", ""), getAttribute(propEl, "value", ""));
    }

    VxmlVar parseVar(Element varEl) {
        return new VxmlVar(getAttribute(varEl, "name", ""), getAttribute(varEl, "expr", null));
    }

    VxmlData parseData(Element dataEl) {
        return new VxmlData(
                getAttribute(dataEl, "name", ""),
                getAttribute(dataEl, "src", null),
                getAttribute(dataEl, "srcexpr", null),
                getAttribute(dataEl, "method", "get"),
                parseNamelist(getAttribute(dataEl, "namelist", null)),
                getAttribute(dataEl, "enctype", null),
                getAttribute(dataEl, "fetchtimeout", null),
                getAttribute(dataEl, "maxage", null),
                getAttribute(dataEl, "maxstale", null),
                getAttribute(dataEl, "cond", null)
        );
    }

    VxmlScript parseScript(Element scriptEl) {
        String inline = scriptEl.getTextContent() != null && !scriptEl.getTextContent().isBlank()
                ? scriptEl.getTextContent().trim()
                : null;
        return new VxmlScript(
                getAttribute(scriptEl, "src", null),
                getAttribute(scriptEl, "srcexpr", null),
                inline,
                getAttribute(scriptEl, "charset", null),
                getAttribute(scriptEl, "fetchtimeout", null),
                getAttribute(scriptEl, "maxage", null),
                getAttribute(scriptEl, "maxstale", null)
        );
    }

    VxmlParam parseParam(Element paramEl) {
        return new VxmlParam(
                getAttribute(paramEl, "name", ""),
                getAttribute(paramEl, "expr", null),
                getAttribute(paramEl, "value", null)
        );
    }

    VxmlFilled parseFilled(Element filledEl) {
        return new VxmlFilled(
                getAttribute(filledEl, "mode", "all"),
                parseNamelist(getAttribute(filledEl, "namelist", null)),
                parseExecutables(filledEl)
        );
    }

    VxmlCatch parseCatch(Element catchEl, String implicitEvent) {
        String eventAttr = implicitEvent != null ? implicitEvent : getAttribute(catchEl, "event", null);
        return new VxmlCatch(
                parseNamelist(eventAttr),
                getIntAttribute(catchEl, "count", 1),
                getAttribute(catchEl, "cond", null),
                parseExecutables(catchEl)
        );
    }

    VxmlNoInput parseNoInput(Element noInputEl) {
        return new VxmlNoInput(getIntAttribute(noInputEl, "count", 1), parseExecutables(noInputEl));
    }

    VxmlNoMatch parseNoMatch(Element noMatchEl) {
        return new VxmlNoMatch(getIntAttribute(noMatchEl, "count", 1), parseExecutables(noMatchEl));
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

    private VxmlGoto parseGoto(Element gotoEl) {
        return new VxmlGoto(
                getAttribute(gotoEl, "next", null),
                getAttribute(gotoEl, "expr", null),
                getAttribute(gotoEl, "nextitem", null),
                getAttribute(gotoEl, "expritem", null)
        );
    }

    private VxmlAssign parseAssign(Element assignEl) {
        return new VxmlAssign(getAttribute(assignEl, "name", ""), getAttribute(assignEl, "expr", null));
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
                currentElseIf = new VxmlElseIf(getAttribute(el, "cond", "true"), new ArrayList<>());
                elseIfs.add(currentElseIf);
            } else if ("else".equalsIgnoreCase(tagName)) {
                state = 2;
                currentElseIf = null;
            } else {
                VxmlExecutable exec = parseExecutable(el);
                if (exec != null) {
                    if (state == 0) thenExecutables.add(exec);
                    else if (state == 1 && currentElseIf != null) currentElseIf.addExecutable(exec);
                    else if (state == 2) elseExecutables.add(exec);
                }
            }
        }
        return new VxmlIf(cond, thenExecutables, elseIfs, elseExecutables);
    }

    private VxmlThrow parseThrow(Element throwEl) {
        return new VxmlThrow(
                getAttribute(throwEl, "event", null),
                getAttribute(throwEl, "eventexpr", null),
                getAttribute(throwEl, "message", null),
                getAttribute(throwEl, "messageexpr", null)
        );
    }

    private VxmlDisconnect parseDisconnect(Element discEl) {
        return new VxmlDisconnect(parseNamelist(getAttribute(discEl, "namelist", null)));
    }

    private VxmlReturn parseReturn(Element retEl) {
        return new VxmlReturn(
                parseNamelist(getAttribute(retEl, "namelist", null)),
                getAttribute(retEl, "event", null),
                getAttribute(retEl, "eventexpr", null),
                getAttribute(retEl, "message", null),
                getAttribute(retEl, "messageexpr", null)
        );
    }

    private VxmlExit parseExit(Element exitEl) {
        return new VxmlExit(getAttribute(exitEl, "expr", null), getAttribute(exitEl, "namelist", null));
    }

    private VxmlClear parseClear(Element clearEl) {
        return new VxmlClear(parseNamelist(getAttribute(clearEl, "namelist", null)));
    }
}
