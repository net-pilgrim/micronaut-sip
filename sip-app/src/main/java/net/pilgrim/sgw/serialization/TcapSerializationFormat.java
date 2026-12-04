package net.pilgrim.sgw.serialization;

/**
 * Supported wire serialization strategies for TCAP over SIP in the Signalling Gateway.
 */
public enum TcapSerializationFormat {
    /** Pure JSON TCAP envelope with JSON component parameters (no binary BER fields). */
    FULL_JSON,
    /** JSON TCAP envelope with binary ASN.1 BER-encoded INAP/CAMEL component payloads (Base64). */
    JSON_BINARY_INAP,
    /** Full ITU-T Q.773 ASN.1 BER binary TCAP envelope and binary INAP/CAMEL payloads. */
    FULL_BINARY
}
