package net.pilgrim.vxml.ast;

/**
 * Interface implemented by VoiceXML elements that can be executed
 * within a block, filled, catch handler, etc.
 */
public sealed interface VxmlExecutable extends VxmlNode permits VxmlAssign, VxmlAudio, VxmlClear, VxmlDisconnect, VxmlExit, VxmlFilled, VxmlGoto, VxmlIf, VxmlNoInput, VxmlNoMatch, VxmlPrompt, VxmlReprompt, VxmlValue, VxmlVar {
}
