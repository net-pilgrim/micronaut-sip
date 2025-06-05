package net.pilgrim.sip.model;

import java.util.*;

/**
 * Models a SIP URI according to RFC 3261 Section 19.1.
 * Example: sip:alice@example.com:5060;transport=udp
 */
public class SipUri {

    private String scheme = "sip";
    private String user;
    private String password;
    private String host;
    private int port = -1;
    private final Map<String, String> parameters = new LinkedHashMap<>();
    private final Map<String, String> headers = new LinkedHashMap<>();

    public SipUri() {}

    public SipUri(String user, String host) {
        this.user = user;
        this.host = host;
    }

    public SipUri(String user, String host, int port) {
        this.user = user;
        this.host = host;
        this.port = port;
    }

    /**
     * Extracts and parses the SIP URI from an address header like From, To, or Contact.
     * Handles display names and header parameters:
     * e.g. "Alice" &lt;sip:alice@example.com&gt;;tag=123 -&gt; sip:alice@example.com
     */
    public static SipUri extractUri(String addressHeader) {
        if (addressHeader == null || addressHeader.trim().isEmpty()) {
            return null;
        }
        String s = addressHeader.trim();
        int start = s.indexOf('<');
        int end = s.indexOf('>', start);
        if (start != -1 && end != -1) {
            return parse(s.substring(start + 1, end).trim());
        }
        // Only strip header parameters after '@' so userinfo parameters (e.g. ;phone-context=) are preserved
        int atIdx = s.indexOf('@');
        int semi = s.indexOf(';', atIdx != -1 ? atIdx + 1 : 0);
        if (semi != -1) {
            return parse(s.substring(0, semi).trim());
        }
        return parse(s);
    }

    public static SipUri parse(String rawUri) {
        if (rawUri == null) {
            throw new IllegalArgumentException("SIP URI cannot be null");
        }
        String s = rawUri.trim();
        // Remove surrounding angle brackets if present: <sip:...>
        if (s.startsWith("<") && s.endsWith(">")) {
            s = s.substring(1, s.length() - 1).trim();
        }

        SipUri uri = new SipUri();
        int schemeColon = s.indexOf(':');
        if (schemeColon == -1) {
            throw new IllegalArgumentException("Invalid SIP URI (missing scheme): " + rawUri);
        }
        uri.scheme = s.substring(0, schemeColon).toLowerCase(Locale.ROOT);
        if (!"sip".equals(uri.scheme) && !"sips".equals(uri.scheme) && !"tel".equals(uri.scheme)) {
            throw new IllegalArgumentException("Unsupported scheme in SIP URI: " + uri.scheme);
        }

        String remainder = s.substring(schemeColon + 1);

        // 1. Strip URI headers (?)
        int qIdx = remainder.indexOf('?');
        if (qIdx != -1) {
            String headerPart = remainder.substring(qIdx + 1);
            remainder = remainder.substring(0, qIdx);
            for (String h : headerPart.split("&")) {
                if (h.isEmpty()) continue;
                int eq = h.indexOf('=');
                if (eq != -1) {
                    uri.headers.put(h.substring(0, eq), h.substring(eq + 1));
                } else {
                    uri.headers.put(h, "");
                }
            }
        }

        // RFC 3966 tel: URI (no hostport)
        if ("tel".equals(uri.scheme)) {
            int semiIdx = remainder.indexOf(';');
            String subscriber;
            if (semiIdx != -1) {
                subscriber = remainder.substring(0, semiIdx).trim();
                parseParameters(remainder.substring(semiIdx + 1), uri.parameters);
            } else {
                subscriber = remainder.trim();
            }
            if (subscriber.isEmpty()) {
                throw new IllegalArgumentException("Invalid tel URI (empty subscriber): " + rawUri);
            }
            uri.user = subscriber;
            return uri;
        }

        // 2. Split [userinfo@]hostport[;parameters] BEFORE searching for ';' so user params (;phone-context=...) stay in userinfo
        int atIdx = remainder.indexOf('@');
        String hostAndParams;
        if (atIdx != -1) {
            String userInfo = remainder.substring(0, atIdx);
            hostAndParams = remainder.substring(atIdx + 1);
            int colonUser = userInfo.indexOf(':');
            if (colonUser != -1) {
                uri.user = userInfo.substring(0, colonUser);
                uri.password = userInfo.substring(colonUser + 1);
            } else {
                uri.user = userInfo;
            }
        } else {
            hostAndParams = remainder;
        }

        // 3. Extract URI parameters (;) from hostport section only
        int semiIdx = hostAndParams.indexOf(';');
        String hostPort;
        if (semiIdx != -1) {
            hostPort = hostAndParams.substring(0, semiIdx).trim();
            parseParameters(hostAndParams.substring(semiIdx + 1), uri.parameters);
        } else {
            hostPort = hostAndParams.trim();
        }

        // 4. Parse and validate hostport: host | host:port | [ipv6] | [ipv6]:port
        if (hostPort.isEmpty()) {
            throw new IllegalArgumentException("Invalid SIP URI (empty host): " + rawUri);
        }
        if (hostPort.startsWith("[")) {
            int closeBracket = hostPort.indexOf(']');
            if (closeBracket == -1) {
                throw new IllegalArgumentException("Invalid SIP URI (unclosed IPv6 literal): " + rawUri);
            }
            uri.host = hostPort.substring(1, closeBracket).trim();
            if (uri.host.isEmpty()) {
                throw new IllegalArgumentException("Invalid SIP URI (empty IPv6 host): " + rawUri);
            }
            if (hostPort.length() > closeBracket + 1) {
                if (hostPort.charAt(closeBracket + 1) != ':') {
                    throw new IllegalArgumentException("Invalid SIP URI hostport: " + rawUri);
                }
                uri.port = parseValidatedPort(hostPort.substring(closeBracket + 2), rawUri);
            }
        } else {
            int colonHost = hostPort.indexOf(':');
            if (colonHost != -1) {
                if (hostPort.indexOf(':', colonHost + 1) != -1) {
                    throw new IllegalArgumentException("Invalid SIP URI (unbracketed IPv6 or extra colon): " + rawUri);
                }
                uri.host = hostPort.substring(0, colonHost).trim();
                uri.port = parseValidatedPort(hostPort.substring(colonHost + 1), rawUri);
            } else {
                uri.host = hostPort;
            }
        }

        if (uri.host == null || uri.host.isEmpty()) {
            throw new IllegalArgumentException("Invalid SIP URI (empty host): " + rawUri);
        }

        return uri;
    }

    private static void parseParameters(String paramPart, Map<String, String> target) {
        for (String p : paramPart.split(";")) {
            String trimmed = p.trim();
            if (trimmed.isEmpty()) continue;
            int eq = trimmed.indexOf('=');
            if (eq != -1) {
                target.put(trimmed.substring(0, eq).trim(), trimmed.substring(eq + 1).trim());
            } else {
                target.put(trimmed, "");
            }
        }
    }

    private static int parseValidatedPort(String portStr, String rawUri) {
        String trimmed = portStr.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Invalid SIP URI (empty port): " + rawUri);
        }
        try {
            int p = Integer.parseInt(trimmed);
            if (p < 1 || p > 65535) {
                throw new IllegalArgumentException("Invalid SIP URI port (must be 1..65535): " + rawUri);
            }
            return p;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid SIP URI port: " + rawUri, e);
        }
    }

    public String getScheme() { return scheme; }
    public void setScheme(String scheme) { this.scheme = scheme; }

    public String getUser() { return user; }
    public void setUser(String user) { this.user = user; }

    public String getPassword() { return password; }
    public void setPassword(String password) { this.password = password; }

    public String getHost() { return host; }
    public void setHost(String host) { this.host = host; }

    public int getPort() { return port; }
    public void setPort(int port) { this.port = port; }

    public Map<String, String> getParameters() { return parameters; }
    public String getParameter(String name) { return parameters.get(name); }
    public void setParameter(String name, String value) { parameters.put(name, value); }

    public Map<String, String> getHeaders() { return headers; }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        sb.append(scheme).append(":");
        if ("tel".equals(scheme)) {
            if (user != null) {
                sb.append(user);
            }
        } else {
            if (user != null && !user.isEmpty()) {
                sb.append(user);
                if (password != null) {
                    sb.append(":").append(password);
                }
                sb.append("@");
            }
            if (host != null && host.contains(":") && !host.startsWith("[")) {
                sb.append("[").append(host).append("]");
            } else {
                sb.append(host != null ? host : "localhost");
            }
            if (port > 0) {
                sb.append(":").append(port);
            }
        }
        for (Map.Entry<String, String> entry : parameters.entrySet()) {
            sb.append(";").append(entry.getKey());
            if (entry.getValue() != null && !entry.getValue().isEmpty()) {
                sb.append("=").append(entry.getValue());
            }
        }
        if (!headers.isEmpty()) {
            sb.append("?");
            boolean first = true;
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if (!first) sb.append("&");
                sb.append(entry.getKey()).append("=").append(entry.getValue());
                first = false;
            }
        }
        return sb.toString();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        SipUri sipUri = (SipUri) o;
        return port == sipUri.port &&
                Objects.equals(scheme, sipUri.scheme) &&
                Objects.equals(user, sipUri.user) &&
                Objects.equals(host, sipUri.host);
    }

    @Override
    public int hashCode() {
        return Objects.hash(scheme, user, host, port);
    }
}
