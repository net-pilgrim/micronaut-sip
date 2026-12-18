package net.pilgrim.sgw.m3ua.sccp;

import java.util.Arrays;

/**
 * ITU-T Q.713 SCCP (Signalling Connection Control Part) Message.
 * Focused on connectionless UDT (Unitdata) transport for TCAP dialogues.
 */
public class SccpMessage {

    public static final int TYPE_UDT = 0x09;
    public static final int TYPE_XUDT = 0x11;
    public static final int TYPE_LUDT = 0x13;

    // Standard Subsystem Numbers (SSN)
    public static final int SSN_MAP_HLR = 6;
    public static final int SSN_MAP_VLR = 7;
    public static final int SSN_MAP_MSC = 8;
    public static final int SSN_CAP_SCF = 146; // CAMEL Service Control Function (SCP)
    public static final int SSN_CAP_SSF = 147; // CAMEL Service Switching Function (SSP)

    private int messageType = TYPE_UDT;
    private int protocolClass = 0;
    private int calledSsn = SSN_CAP_SCF;
    private int callingSsn = SSN_CAP_SSF;
    private int calledPc = 0;
    private int callingPc = 0;
    private byte[] userData = new byte[0];

    public SccpMessage() {}

    public static SccpMessage udt(int callingSsn, int calledSsn, byte[] tcapBytes) {
        SccpMessage msg = new SccpMessage();
        msg.setCallingSsn(callingSsn);
        msg.setCalledSsn(calledSsn);
        msg.setUserData(tcapBytes);
        return msg;
    }

    public int getMessageType() {
        return messageType;
    }

    public void setMessageType(int messageType) {
        this.messageType = messageType;
    }

    public int getProtocolClass() {
        return protocolClass;
    }

    public void setProtocolClass(int protocolClass) {
        this.protocolClass = protocolClass;
    }

    public int getCalledSsn() {
        return calledSsn;
    }

    public void setCalledSsn(int calledSsn) {
        this.calledSsn = calledSsn;
    }

    public int getCallingSsn() {
        return callingSsn;
    }

    public void setCallingSsn(int callingSsn) {
        this.callingSsn = callingSsn;
    }

    public int getCalledPc() {
        return calledPc;
    }

    public void setCalledPc(int calledPc) {
        this.calledPc = calledPc;
    }

    public int getCallingPc() {
        return callingPc;
    }

    public void setCallingPc(int callingPc) {
        this.callingPc = callingPc;
    }

    public byte[] getUserData() {
        return userData;
    }

    public void setUserData(byte[] userData) {
        this.userData = userData != null ? userData : new byte[0];
    }
}
