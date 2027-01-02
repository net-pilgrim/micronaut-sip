package net.pilgrim.sip.config;

import io.micronaut.context.annotation.ConfigurationProperties;
import net.pilgrim.sip.model.SipTransport;

import java.util.ArrayList;
import java.util.List;

/**
 * Configuration for automatic outbound SIP REGISTER bindings against a registrar/proxy (RFC 3261 §10).
 */
@ConfigurationProperties("sip.registration")
public class SipRegistrationConfiguration {

    private boolean enabled = false;
    private String registrarUri = "sip:127.0.0.1:5080";
    private String domain;
    private List<String> users = new ArrayList<>();
    private SipTransport transport = SipTransport.UDP;
    private int expiresSeconds = 60;
    private int refreshMarginSeconds = 15;
    private int retryDelaySeconds = 5;
    private String contactHost;
    private int contactPort = 0;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getRegistrarUri() {
        return registrarUri;
    }

    public void setRegistrarUri(String registrarUri) {
        this.registrarUri = registrarUri;
    }

    public String getDomain() {
        return domain;
    }

    public void setDomain(String domain) {
        this.domain = domain;
    }

    public List<String> getUsers() {
        return users;
    }

    public void setUsers(List<String> users) {
        this.users = users != null ? users : new ArrayList<>();
    }

    public SipTransport getTransport() {
        return transport;
    }

    public void setTransport(SipTransport transport) {
        this.transport = transport != null ? transport : SipTransport.UDP;
    }

    public int getExpiresSeconds() {
        return expiresSeconds;
    }

    public void setExpiresSeconds(int expiresSeconds) {
        this.expiresSeconds = expiresSeconds;
    }

    public int getRefreshMarginSeconds() {
        return refreshMarginSeconds;
    }

    public void setRefreshMarginSeconds(int refreshMarginSeconds) {
        this.refreshMarginSeconds = refreshMarginSeconds;
    }

    public int getRetryDelaySeconds() {
        return retryDelaySeconds;
    }

    public void setRetryDelaySeconds(int retryDelaySeconds) {
        this.retryDelaySeconds = retryDelaySeconds;
    }

    public String getContactHost() {
        return contactHost;
    }

    public void setContactHost(String contactHost) {
        this.contactHost = contactHost;
    }

    public int getContactPort() {
        return contactPort;
    }

    public void setContactPort(int contactPort) {
        this.contactPort = contactPort;
    }
}
