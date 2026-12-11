package net.pilgrim.vxml.parser;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.StringReader;
import java.io.StringWriter;
import java.util.Arrays;
import java.util.List;

/**
 * Thread-safe XXE-hardened DOM parsing and XML attribute helper utilities for VoiceXML parsing.
 */
final class VxmlDomUtils {

    private VxmlDomUtils() {}

    static Document parseHardenedDom(String xmlContent) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        DocumentBuilder builder = factory.newDocumentBuilder();
        return builder.parse(new InputSource(new StringReader(xmlContent)));
    }

    static Element findFirstChildElement(Element parent, String localName) {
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

    static boolean hasChildElements(Element el) {
        NodeList children = el.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            if (children.item(i).getNodeType() == Node.ELEMENT_NODE) {
                return true;
            }
        }
        return false;
    }

    static String serializeElement(Element element) {
        try {
            TransformerFactory tf = TransformerFactory.newInstance();
            tf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            Transformer transformer = tf.newTransformer();
            transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes");
            StringWriter writer = new StringWriter();
            transformer.transform(new DOMSource(element), new StreamResult(writer));
            return writer.toString().trim();
        } catch (Exception e) {
            return element.getTextContent();
        }
    }

    static List<String> parseNamelist(String str) {
        if (str == null || str.isBlank()) {
            return List.of();
        }
        return Arrays.stream(str.trim().split("\\s+"))
                .filter(s -> !s.isBlank())
                .toList();
    }

    static String getLocalTagName(Element el) {
        String name = el.getLocalName();
        return name != null ? name : el.getNodeName();
    }

    static String getAttribute(Element el, String name, String defaultValue) {
        if (el.hasAttribute(name)) {
            String val = el.getAttribute(name);
            return val != null ? val.trim() : defaultValue;
        }
        return defaultValue;
    }

    static boolean getBooleanAttribute(Element el, String name, boolean defaultValue) {
        if (el.hasAttribute(name)) {
            return Boolean.parseBoolean(el.getAttribute(name).trim());
        }
        return defaultValue;
    }

    static int getIntAttribute(Element el, String name, int defaultValue) {
        if (el.hasAttribute(name)) {
            try {
                return Integer.parseInt(el.getAttribute(name).trim());
            } catch (NumberFormatException ignored) {}
        }
        return defaultValue;
    }

    static double getDoubleAttribute(Element el, String name, double defaultValue) {
        if (el.hasAttribute(name)) {
            try {
                return Double.parseDouble(el.getAttribute(name).trim());
            } catch (NumberFormatException ignored) {}
        }
        return defaultValue;
    }

    static double parseDbAttribute(String val) {
        if (val == null || val.isBlank()) return 0.0;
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

    static long parseTimeout(String timeoutStr) {
        if (timeoutStr == null || timeoutStr.isBlank()) return 5000L;
        String clean = timeoutStr.trim().toLowerCase();
        try {
            if (clean.endsWith("ms")) {
                return Long.parseLong(clean.substring(0, clean.length() - 2).trim());
            } else if (clean.endsWith("s")) {
                double secs = Double.parseDouble(clean.substring(0, clean.length() - 1).trim());
                return (long) (secs * 1000);
            }
            return Long.parseLong(clean);
        } catch (NumberFormatException ignored) {
            return 5000L;
        }
    }
}
