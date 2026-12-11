package net.pilgrim.vxml.ast;

/**
 * Interface implemented by VoiceXML elements that can be executed
 * within a block, filled, catch handler, etc.
 */
public sealed interface VxmlExecutable extends VxmlNode permits VxmlAssign, VxmlAudio, VxmlCancel, VxmlCatch, VxmlClear, VxmlData, VxmlDisconnect, VxmlExit, VxmlFilled, VxmlForEach, VxmlGoto, VxmlIf, VxmlMediaElement, VxmlNoInput, VxmlNoMatch, VxmlPrompt, VxmlReprompt, VxmlReturn, VxmlScript, VxmlSend, VxmlThrow, VxmlValue, VxmlVar {
}
