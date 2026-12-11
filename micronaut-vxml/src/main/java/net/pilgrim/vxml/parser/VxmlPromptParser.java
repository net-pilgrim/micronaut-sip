package net.pilgrim.vxml.parser;

import net.pilgrim.vxml.ast.*;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static net.pilgrim.vxml.parser.VxmlDomUtils.*;

/**
 * Parses VoiceXML 2.0/2.1/3.0 prompt, SSML, media ({@code <media>}, {@code <audio>},
 * {@code <par>}, {@code <seq>}), {@code <mark>}, and {@code <value>} elements.
 */
final class VxmlPromptParser {

    private static final Set<String> SSML_TAGS = Set.of(
            "speak", "break", "say-as", "emphasis", "prosody", "s", "p", "voice", "sub"
    );

    private VxmlExecutableParser executableParser;

    void setExecutableParser(VxmlExecutableParser executableParser) {
        this.executableParser = executableParser;
    }

    VxmlPrompt parsePrompt(Element promptEl) {
        boolean bargeIn = getBooleanAttribute(promptEl, "bargein", true);
        long timeoutMs = parseTimeout(getAttribute(promptEl, "timeout", "5000"));
        String cond = getAttribute(promptEl, "cond", null);
        int count = getIntAttribute(promptEl, "count", 1);
        return new VxmlPrompt(bargeIn, timeoutMs, cond, count, parsePromptContents(promptEl));
    }

    List<VxmlPromptContent> parsePromptContents(Element containerEl) {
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

    VxmlAudio parseAudio(Element audioEl) {
        String src = getAttribute(audioEl, "src", null);
        String expr = getAttribute(audioEl, "expr", null);
        String alt = getAttribute(audioEl, "alt", null);
        if (alt == null && audioEl.getTextContent() != null && !audioEl.getTextContent().isBlank()) {
            alt = audioEl.getTextContent().trim();
        }
        return new VxmlAudio(src, expr, alt);
    }

    VxmlMediaElement parseMediaElement(Element mediaEl) {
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

    VxmlValue parseValue(Element valEl) {
        return new VxmlValue(getAttribute(valEl, "expr", ""));
    }

    VxmlForEach parseForEach(Element feEl) {
        String arrayExpr = getAttribute(feEl, "array", "");
        String itemName = getAttribute(feEl, "item", "");
        List<VxmlExecutable> executables = executableParser != null ? executableParser.parseExecutables(feEl) : List.of();
        List<VxmlPromptContent> promptContents = parsePromptContents(feEl);
        return new VxmlForEach(arrayExpr, itemName, executables, promptContents);
    }

    private VxmlPar parsePar(Element parEl) {
        return new VxmlPar(getAttribute(parEl, "cond", null), parsePromptContents(parEl));
    }

    private VxmlSeq parseSeq(Element seqEl) {
        return new VxmlSeq(getAttribute(seqEl, "cond", null), parsePromptContents(seqEl));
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
        return new VxmlSsml(tagName, attrs, parsePromptContents(ssmlEl));
    }

    private VxmlMark parseMark(Element markEl) {
        return new VxmlMark(getAttribute(markEl, "name", null), getAttribute(markEl, "nameexpr", null));
    }
}
