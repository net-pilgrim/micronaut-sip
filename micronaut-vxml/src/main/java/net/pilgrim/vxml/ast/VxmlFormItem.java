package net.pilgrim.vxml.ast;

/**
 * Interface implemented by items inside a VoiceXML {@code <form>}
 * (e.g. block, field, var).
 */
public sealed interface VxmlFormItem extends VxmlNode permits VxmlBlock, VxmlField, VxmlRecord, VxmlVar {

    String getName();

    String getCond();
}
