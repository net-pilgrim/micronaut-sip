package net.pilgrim.vxml.ast;

/**
 * Interface for elements allowed inside a VoiceXML {@code <prompt>}.
 */
public sealed interface VxmlPromptContent extends VxmlNode permits VxmlTextContent, VxmlValue, VxmlAudio, VxmlForEach, VxmlMark, VxmlMediaElement, VxmlPar, VxmlSeq, VxmlSsml {
}
