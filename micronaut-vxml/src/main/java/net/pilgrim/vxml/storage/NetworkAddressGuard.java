package net.pilgrim.vxml.storage;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class NetworkAddressGuard {

    public static final List<String> DEFAULT_CLASSPATH_PREFIXES = List.of("prompts/", "vxml/");
    private static final int MAX_HTTP_HEADER_BYTES = 64 * 1024;

    public record HttpFetchResult(int statusCode, byte[] body) {}

    private NetworkAddressGuard() {}

    public static void assertPublicHost(String host) {
        resolveAndValidatePublicAddress(host);
    }

    /**
     * Resolves all DNS addresses for {@code host}, rejects if any resolved address is restricted,
     * and returns the first validated address for connection pinning (prevents DNS rebinding TOCTOU).
     */
    public static InetAddress resolveAndValidatePublicAddress(String host) {
        if (host == null || host.isBlank()) {
            throw new SecurityException("SSRF blocked: host is blank or null");
        }
        try {
            InetAddress[] addrs = InetAddress.getAllByName(host);
            if (addrs == null || addrs.length == 0) {
                throw new SecurityException("SSRF blocked: no addresses resolved for host '" + host + "'");
            }
            for (InetAddress addr : addrs) {
                if (isRestrictedIp(addr)) {
                    throw new SecurityException("SSRF blocked: host '" + host + "' resolves to restricted address: " + addr.getHostAddress());
                }
            }
            return addrs[0];
        } catch (UnknownHostException e) {
            throw new SecurityException("SSRF blocked: failed to resolve host '" + host + "'", e);
        }
    }

    public static void assertAllowedHost(String host, List<String> allowedHosts) {
        if (allowedHosts == null || allowedHosts.isEmpty()) {
            return;
        }
        String lowerHost = host.toLowerCase(Locale.ROOT);
        for (String allowedHost : allowedHosts) {
            if (allowedHost == null || allowedHost.isBlank()) {
                continue;
            }
            String lowerAllowed = allowedHost.trim().toLowerCase(Locale.ROOT);
            if (lowerHost.equals(lowerAllowed) || lowerHost.endsWith("." + lowerAllowed)) {
                return;
            }
        }
        throw new SecurityException("Host '" + host + "' is not permitted by allowed-hosts configuration");
    }

    public static String validateClasspathPath(String rawPath, List<String> allowedPrefixes) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new SecurityException("Classpath resource path cannot be blank");
        }
        if (rawPath.indexOf('\0') >= 0 || rawPath.indexOf('\\') >= 0) {
            throw new SecurityException("Invalid character in classpath resource path: " + rawPath);
        }
        String normalized = rawPath.startsWith("/") ? rawPath.substring(1) : rawPath;
        for (String segment : normalized.split("/")) {
            if ("..".equals(segment)) {
                throw new SecurityException("Path traversal forbidden in classpath resource: " + rawPath);
            }
        }
        List<String> prefixes = (allowedPrefixes == null || allowedPrefixes.isEmpty())
                ? DEFAULT_CLASSPATH_PREFIXES
                : allowedPrefixes;
        for (String prefix : prefixes) {
            if (normalized.startsWith(prefix)) {
                return normalized;
            }
        }
        throw new SecurityException("Classpath resource outside allowed prefixes " + prefixes + ": " + rawPath);
    }

    public static boolean isAllowedClasspathPath(String rawPath) {
        try {
            validateClasspathPath(rawPath, DEFAULT_CLASSPATH_PREFIXES);
            return true;
        } catch (SecurityException e) {
            return false;
        }
    }

    public static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] data = new byte[8192];
        long totalBytes = 0;
        int nRead;
        while ((nRead = in.read(data, 0, data.length)) != -1) {
            totalBytes += nRead;
            if (totalBytes > maxBytes) {
                throw new IOException("Response exceeds max size: " + maxBytes);
            }
            buffer.write(data, 0, nRead);
        }
        return buffer.toByteArray();
    }

    /**
     * Performs an HTTP/HTTPS GET pinned to the DNS-validated {@link InetAddress} so DNS rebinding
     * cannot redirect the outbound TCP socket to a restricted IP after validation.
     */
    public static HttpFetchResult fetchPinned(URI uri,
                                              boolean ssrfProtectionEnabled,
                                              int connectTimeoutMs,
                                              int readTimeoutMs,
                                              int maxBytes,
                                              Map<String, String> extraHeaders) throws IOException {
        String scheme = uri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new SecurityException("Unsupported URI scheme: " + scheme);
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new SecurityException("Invalid URI host: " + uri);
        }

        InetAddress pinned = ssrfProtectionEnabled
                ? resolveAndValidatePublicAddress(host)
                : InetAddress.getByName(host);

        boolean https = "https".equalsIgnoreCase(scheme);
        int port = uri.getPort() > 0 ? uri.getPort() : (https ? 443 : 80);

        if (https) {
            return fetchPinnedHttps(uri, host, port, pinned, connectTimeoutMs, readTimeoutMs, maxBytes, extraHeaders);
        }
        return fetchPinnedHttp(uri, host, port, pinned, connectTimeoutMs, readTimeoutMs, maxBytes, extraHeaders);
    }

    private static HttpFetchResult fetchPinnedHttps(URI uri,
                                                    String host,
                                                    int port,
                                                    InetAddress pinned,
                                                    int connectTimeoutMs,
                                                    int readTimeoutMs,
                                                    int maxBytes,
                                                    Map<String, String> extraHeaders) throws IOException {
        URL url = uri.toURL();
        HttpsURLConnection conn = (HttpsURLConnection) url.openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(connectTimeoutMs);
        conn.setReadTimeout(readTimeoutMs);
        conn.setSSLSocketFactory(new PinnedSslSocketFactory((SSLSocketFactory) SSLSocketFactory.getDefault(), pinned, host, port, connectTimeoutMs));
        if (extraHeaders != null) {
            extraHeaders.forEach(conn::setRequestProperty);
        }
        try {
            int status = conn.getResponseCode();
            if (status >= 300 && status < 400) {
                throw new SecurityException("HTTP redirects are not followed for security: " + status);
            }
            if (status < 200 || status >= 300) {
                return new HttpFetchResult(status, new byte[0]);
            }
            long contentLength = conn.getContentLengthLong();
            if (contentLength > maxBytes) {
                throw new IOException("HTTP response size (" + contentLength + " bytes) exceeds max size: " + maxBytes);
            }
            try (InputStream in = conn.getInputStream()) {
                return new HttpFetchResult(status, readBounded(in, maxBytes));
            }
        } finally {
            conn.disconnect();
        }
    }

    private static HttpFetchResult fetchPinnedHttp(URI uri,
                                                   String host,
                                                   int port,
                                                   InetAddress pinned,
                                                   int connectTimeoutMs,
                                                   int readTimeoutMs,
                                                   int maxBytes,
                                                   Map<String, String> extraHeaders) throws IOException {
        String rawPath = uri.getRawPath();
        String target = (rawPath == null || rawPath.isEmpty()) ? "/" : rawPath;
        if (uri.getRawQuery() != null) {
            target = target + "?" + uri.getRawQuery();
        }
        if (target.indexOf('\r') >= 0 || target.indexOf('\n') >= 0) {
            throw new SecurityException("Invalid CR/LF in HTTP request target");
        }
        String hostHeader = (uri.getPort() > 0 && uri.getPort() != 80) ? host + ":" + uri.getPort() : host;

        StringBuilder req = new StringBuilder();
        req.append("GET ").append(target).append(" HTTP/1.1\r\n");
        req.append("Host: ").append(hostHeader).append("\r\n");
        req.append("Connection: close\r\n");
        if (extraHeaders != null) {
            for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
                String k = entry.getKey();
                String v = entry.getValue();
                if (k != null && v != null && k.indexOf('\r') < 0 && k.indexOf('\n') < 0
                        && v.indexOf('\r') < 0 && v.indexOf('\n') < 0) {
                    req.append(k).append(": ").append(v).append("\r\n");
                }
            }
        }
        req.append("\r\n");

        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(pinned, port), connectTimeoutMs);
            socket.setSoTimeout(readTimeoutMs);
            OutputStream out = socket.getOutputStream();
            out.write(req.toString().getBytes(StandardCharsets.US_ASCII));
            out.flush();

            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            String statusLine = readHeaderLine(in, MAX_HTTP_HEADER_BYTES);
            if (statusLine == null) {
                throw new IOException("Empty HTTP response from " + uri);
            }
            String[] statusParts = statusLine.split(" ", 3);
            if (statusParts.length < 2) {
                throw new IOException("Malformed HTTP status line: " + statusLine);
            }
            int status;
            try {
                status = Integer.parseInt(statusParts[1]);
            } catch (NumberFormatException e) {
                throw new IOException("Invalid HTTP status code: " + statusLine, e);
            }

            long contentLength = -1;
            boolean chunked = false;
            int headerBytes = statusLine.length();
            String line;
            while ((line = readHeaderLine(in, MAX_HTTP_HEADER_BYTES - headerBytes)) != null && !line.isEmpty()) {
                headerBytes += line.length() + 2;
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                    String val = line.substring(colon + 1).trim();
                    if ("content-length".equals(name)) {
                        contentLength = Long.parseLong(val);
                    } else if ("transfer-encoding".equals(name) && val.toLowerCase(Locale.ROOT).contains("chunked")) {
                        chunked = true;
                    }
                }
            }

            if (status >= 300 && status < 400) {
                throw new SecurityException("HTTP redirects are not followed for security: " + status);
            }
            if (status < 200 || status >= 300) {
                return new HttpFetchResult(status, new byte[0]);
            }
            if (contentLength > maxBytes) {
                throw new IOException("HTTP response size (" + contentLength + " bytes) exceeds max size: " + maxBytes);
            }
            byte[] body = chunked
                    ? readChunkedBounded(in, maxBytes)
                    : (contentLength >= 0 ? readExactBounded(in, (int) contentLength) : readBounded(in, maxBytes));
            return new HttpFetchResult(status, body);
        }
    }

    private static String readHeaderLine(InputStream in, int remainingBudget) throws IOException {
        if (remainingBudget <= 0) {
            throw new IOException("HTTP response headers exceed max size");
        }
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int prev = -1;
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                byte[] raw = buf.toByteArray();
                int len = (prev == '\r' && raw.length > 0) ? raw.length - 1 : raw.length;
                return new String(raw, 0, len, StandardCharsets.ISO_8859_1);
            }
            if (buf.size() >= remainingBudget) {
                throw new IOException("HTTP response headers exceed max size");
            }
            buf.write(b);
            prev = b;
        }
        return buf.size() == 0 ? null : buf.toString(StandardCharsets.ISO_8859_1);
    }

    private static byte[] readExactBounded(InputStream in, int length) throws IOException {
        byte[] out = new byte[length];
        int offset = 0;
        while (offset < length) {
            int n = in.read(out, offset, length - offset);
            if (n < 0) {
                break;
            }
            offset += n;
        }
        if (offset == length) {
            return out;
        }
        byte[] truncated = new byte[offset];
        System.arraycopy(out, 0, truncated, 0, offset);
        return truncated;
    }

    private static byte[] readChunkedBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        while (true) {
            String sizeLine = readHeaderLine(in, 1024);
            if (sizeLine == null) {
                break;
            }
            int semi = sizeLine.indexOf(';');
            String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
            int chunkSize = Integer.parseInt(hex, 16);
            if (chunkSize == 0) {
                break;
            }
            if (out.size() + (long) chunkSize > maxBytes) {
                throw new IOException("Response exceeds max size: " + maxBytes);
            }
            int remaining = chunkSize;
            while (remaining > 0) {
                int n = in.read(buf, 0, Math.min(buf.length, remaining));
                if (n < 0) {
                    throw new IOException("Unexpected EOF in chunked HTTP response");
                }
                out.write(buf, 0, n);
                remaining -= n;
            }
            // consume trailing CRLF after chunk payload
            readHeaderLine(in, 16);
        }
        return out.toByteArray();
    }

    private static final class PinnedSslSocketFactory extends SSLSocketFactory {
        private final SSLSocketFactory delegate;
        private final InetAddress pinned;
        private final String sniHost;
        private final int port;
        private final int connectTimeoutMs;

        PinnedSslSocketFactory(SSLSocketFactory delegate, InetAddress pinned, String sniHost, int port, int connectTimeoutMs) {
            this.delegate = delegate;
            this.pinned = pinned;
            this.sniHost = sniHost;
            this.port = port;
            this.connectTimeoutMs = connectTimeoutMs;
        }

        private Socket openPinnedTls(int targetPort) throws IOException {
            Socket plain = new Socket();
            plain.connect(new InetSocketAddress(pinned, targetPort), connectTimeoutMs);
            return delegate.createSocket(plain, sniHost, targetPort, true);
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return delegate.getDefaultCipherSuites();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return delegate.getSupportedCipherSuites();
        }

        @Override
        public Socket createSocket(Socket s, String host, int p, boolean autoClose) throws IOException {
            return delegate.createSocket(s, sniHost, p, autoClose);
        }

        @Override
        public Socket createSocket(String host, int p) throws IOException {
            return openPinnedTls(p);
        }

        @Override
        public Socket createSocket(String host, int p, InetAddress localHost, int localPort) throws IOException {
            return openPinnedTls(p);
        }

        @Override
        public Socket createSocket(InetAddress address, int p) throws IOException {
            return openPinnedTls(p);
        }

        @Override
        public Socket createSocket(InetAddress address, int p, InetAddress localAddress, int localPort) throws IOException {
            return openPinnedTls(p);
        }

        @Override
        public Socket createSocket() throws IOException {
            return openPinnedTls(port);
        }
    }

    public static boolean isRestrictedIp(InetAddress addr) {
        if (addr.isLoopbackAddress() || addr.isAnyLocalAddress() || addr.isLinkLocalAddress() || addr.isSiteLocalAddress() || addr.isMulticastAddress()) {
            return true;
        }

        byte[] bytes = addr.getAddress();
        if (bytes.length == 4) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            int b2 = bytes[2] & 0xFF;

            // 0.0.0.0/8
            if (b0 == 0) return true;
            // 10.0.0.0/8
            if (b0 == 10) return true;
            // 100.64.0.0/10 (CGNAT 100.64.0.0 - 100.127.255.255)
            if (b0 == 100 && (b1 & 0xC0) == 64) return true;
            // 127.0.0.0/8
            if (b0 == 127) return true;
            // 169.254.0.0/16
            if (b0 == 169 && b1 == 254) return true;
            // 172.16.0.0/12 (172.16.0.0 - 172.31.255.255)
            if (b0 == 172 && (b1 & 0xF0) == 16) return true;
            // 192.0.0.0/24 (IETF protocol assignments)
            if (b0 == 192 && b1 == 0 && b2 == 0) return true;
            // 192.168.0.0/16
            if (b0 == 192 && b1 == 168) return true;
            // 198.18.0.0/15 (Benchmarking 198.18.0.0 - 198.19.255.255)
            if (b0 == 198 && (b1 & 0xFE) == 18) return true;
            // 240.0.0.0/4 (Reserved + 255.255.255.255 broadcast)
            if ((b0 & 0xF0) == 240) return true;
        } else if (bytes.length == 16) {
            // Check IPv4-mapped (::ffff:x.x.x.x) and IPv4-compatible (::x.x.x.x)
            if (isIpv4Mapped(bytes) || isIpv4Compatible(bytes)) {
                byte[] ipv4 = new byte[4];
                System.arraycopy(bytes, 12, ipv4, 0, 4);
                try {
                    return isRestrictedIp(InetAddress.getByAddress(ipv4));
                } catch (UnknownHostException e) {
                    return true;
                }
            }

            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            int b2 = bytes[2] & 0xFF;
            int b3 = bytes[3] & 0xFF;

            // fc00::/7 (Unique local address)
            if ((b0 & 0xFE) == 0xFC) return true;

            // fe80::/10 (Link-local address)
            if (b0 == 0xFE && (b1 & 0xC0) == 0x80) return true;

            // 64:ff9b::/96 & 64:ff9b:1::/48 (NAT64)
            if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B) return true;

            // 2002::/16 (6to4)
            if (b0 == 0x20 && b1 == 0x02) return true;

            // 2001::/32 (Teredo)
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) return true;
        }

        return false;
    }

    private static boolean isIpv4Mapped(byte[] bytes) {
        for (int i = 0; i < 10; i++) {
            if (bytes[i] != 0) return false;
        }
        return (bytes[10] & 0xFF) == 0xFF && (bytes[11] & 0xFF) == 0xFF;
    }

    private static boolean isIpv4Compatible(byte[] bytes) {
        for (int i = 0; i < 12; i++) {
            if (bytes[i] != 0) return false;
        }
        return true;
    }
}
