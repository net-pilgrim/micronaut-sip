package net.pilgrim.sgw.config;

import io.micronaut.context.annotation.ConfigurationProperties;
import net.pilgrim.sgw.serialization.TcapSerializationFormat;

/**
 * Configuration properties for the Dummy Signalling Gateway (TCAP over SIP).
 */
@ConfigurationProperties("sgw")
public class SignallingGatewayConfiguration {

    public enum DeliveryMode {
        RESPONSE_BODY,
        SERVER_INFO,
        BOTH
    }

    public enum ScpProtocol {
        SIP,
        M3UA
    }

    private boolean enabled = true;
    private String uriPrefix = "sgw";
    private DeliveryMode deliveryMode = DeliveryMode.BOTH;
    private TcapSerializationFormat serializationFormat = TcapSerializationFormat.FULL_JSON;
    private long dialogueTtlSeconds = 300;
    private String defaultApplicationContext = "dummy-map-v3";
    private String advertisedIp;
    private String redirectTarget; // Optional host:port (e.g. SIP proxy) for 302 redirects when services are split across containers

    // SCP Integration Settings
    private boolean scpEnabled = false;
    private ScpProtocol scpProtocol = ScpProtocol.SIP;
    private String scpTargetUri = "sip:scp@127.0.0.1:5080";
    private String scpM3uaHost = "127.0.0.1";
    private int scpM3uaPort = 2905;
    private String scpM3uaTransport = "TCP";
    private int scpServiceKey = 1;
    private long scpTimeoutMs = 3000;

    public boolean isScpEnabled() {
        return scpEnabled;
    }

    public void setScpEnabled(boolean scpEnabled) {
        this.scpEnabled = scpEnabled;
    }

    public ScpProtocol getScpProtocol() {
        return scpProtocol;
    }

    public void setScpProtocol(ScpProtocol scpProtocol) {
        this.scpProtocol = scpProtocol;
    }

    public String getScpTargetUri() {
        return scpTargetUri;
    }

    public void setScpTargetUri(String scpTargetUri) {
        this.scpTargetUri = scpTargetUri;
    }

    public String getScpM3uaHost() {
        return scpM3uaHost;
    }

    public void setScpM3uaHost(String scpM3uaHost) {
        this.scpM3uaHost = scpM3uaHost;
    }

    public int getScpM3uaPort() {
        return scpM3uaPort;
    }

    public void setScpM3uaPort(int scpM3uaPort) {
        this.scpM3uaPort = scpM3uaPort;
    }

    public String getScpM3uaTransport() {
        return scpM3uaTransport;
    }

    public void setScpM3uaTransport(String scpM3uaTransport) {
        this.scpM3uaTransport = scpM3uaTransport;
    }

    public int getScpServiceKey() {
        return scpServiceKey;
    }

    public void setScpServiceKey(int scpServiceKey) {
        this.scpServiceKey = scpServiceKey;
    }

    public long getScpTimeoutMs() {
        return scpTimeoutMs;
    }

    public void setScpTimeoutMs(long scpTimeoutMs) {
        this.scpTimeoutMs = scpTimeoutMs;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getUriPrefix() {
        return uriPrefix;
    }

    public void setUriPrefix(String uriPrefix) {
        this.uriPrefix = uriPrefix;
    }

    public TcapSerializationFormat getSerializationFormat() {
        return serializationFormat;
    }

    public void setSerializationFormat(TcapSerializationFormat serializationFormat) {
        this.serializationFormat = serializationFormat;
    }

    public DeliveryMode getDeliveryMode() {
        return deliveryMode;
    }

    public void setDeliveryMode(DeliveryMode deliveryMode) {
        this.deliveryMode = deliveryMode;
    }

    public long getDialogueTtlSeconds() {
        return dialogueTtlSeconds;
    }

    public void setDialogueTtlSeconds(long dialogueTtlSeconds) {
        this.dialogueTtlSeconds = dialogueTtlSeconds;
    }

    public String getDefaultApplicationContext() {
        return defaultApplicationContext;
    }

    public void setDefaultApplicationContext(String defaultApplicationContext) {
        this.defaultApplicationContext = defaultApplicationContext;
    }

    public String getAdvertisedIp() {
        return advertisedIp;
    }

    public void setAdvertisedIp(String advertisedIp) {
        this.advertisedIp = advertisedIp;
    }

    public String getRedirectTarget() {
        return redirectTarget;
    }

    public void setRedirectTarget(String redirectTarget) {
        this.redirectTarget = redirectTarget;
    }
}
