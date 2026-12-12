package net.pilgrim.vxml.loader;

import io.micronaut.core.io.ResourceResolver;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import net.pilgrim.vxml.ast.VxmlDocument;
import net.pilgrim.vxml.config.VxmlConfiguration;
import net.pilgrim.vxml.parser.VxmlParser;
import net.pilgrim.vxml.storage.NetworkAddressGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Loads and parses VoiceXML documents from inline XML, classpath resources,
 * local filesystem files, or remote HTTP/HTTPS endpoints with SSRF guardrails.
 */
@Singleton
public class VxmlDocumentLoader {

    private static final Logger LOG = LoggerFactory.getLogger(VxmlDocumentLoader.class);

    private final VxmlConfiguration config;
    private final VxmlParser parser;

    private interface RawContentSource {
        String load(String rawUri) throws Exception;
    }

    private final java.util.Map<String, RawContentSource> rawContentSources;

    @Inject
    public VxmlDocumentLoader(VxmlConfiguration config) {
        this.config = config != null ? config : new VxmlConfiguration();
        this.parser = new VxmlParser();
        this.rawContentSources = new java.util.HashMap<>();
        rawContentSources.put("inline", rawUri -> rawUri.substring("inline:".length()).trim());
        rawContentSources.put("classpath", rawUri -> {
            String path = rawUri.substring("classpath:".length());
            if (path.startsWith("/")) {
                path = path.substring(1);
            }
            return loadRawFromClasspath(path);
        });
        rawContentSources.put("http", this::loadRawFromHttp);
        rawContentSources.put("https", this::loadRawFromHttp);
        rawContentSources.put("file", rawUri -> {
            String filePath = rawUri.startsWith("file://") ? rawUri.substring("file://".length()) : rawUri;
            return loadRawFromFile(filePath);
        });
    }

    public VxmlDocumentLoader() {
        this(new VxmlConfiguration());
    }

    public VxmlDocument loadDocument(String uri) throws Exception {
        String xml = loadRawContent(uri);
        return parser.parse(xml);
    }

    /**
     * Loads and parses arbitrary XML data into a hardened W3C DOM {@link org.w3c.dom.Document}
     * (used by VoiceXML 2.1 / 3.0 {@code <data>}).
     */
    public org.w3c.dom.Document loadXmlDom(String uri) throws Exception {
        String xml = loadRawContent(uri);
        return parser.parseXmlDom(xml);
    }

    /**
     * Loads raw UTF-8 text content from inline text, classpath, file, or HTTP/HTTPS with full SSRF guardrails
     * (used by {@code <vxml>}, {@code <data>}, and {@code <script>}).
     */
    public String loadRawContent(String uri) throws Exception {
        if (uri == null || uri.isBlank()) {
            throw new IllegalArgumentException("VoiceXML URI cannot be blank");
        }

        String rawUri = uri.trim();

        if (rawUri.startsWith("<")) {
            return rawUri;
        }

        int colonIdx = rawUri.indexOf(':');
        if (colonIdx > 0 && colonIdx < 10) {
            String scheme = rawUri.substring(0, colonIdx).toLowerCase();
            RawContentSource source = rawContentSources.get(scheme);
            if (source != null) {
                return source.load(rawUri);
            }
        }

        if (rawUri.startsWith("/vxml/")) {
            return rawContentSources.get("classpath").load("classpath:" + rawUri);
        }

        return rawContentSources.get("file").load(rawUri);
    }

    private final ResourceResolver resourceResolver = new ResourceResolver();

    private String loadRawFromClasspath(String resourcePath) throws Exception {
        String normalized = resourcePath.startsWith("/") ? resourcePath.substring(1) : resourcePath;
        InputStream is = resourceResolver.getResourceAsStream("classpath:" + normalized)
                .orElseThrow(() -> new FileNotFoundException("VoiceXML classpath resource not found: " + resourcePath));

        try (InputStream in = is) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private String loadRawFromFile(String filePath) throws Exception {
        if (filePath.indexOf('\0') >= 0) {
            throw new SecurityException("Null byte forbidden in path: " + filePath);
        }
        String docDir = config.getDocumentDirectory();
        if (docDir == null || docDir.isBlank()) {
            throw new SecurityException("Local VoiceXML file loading disabled");
        }
        Path root = Paths.get(docDir).toAbsolutePath().normalize();
        Path raw = Paths.get(filePath);
        Path path = (raw.isAbsolute() ? raw : root.resolve(raw)).toAbsolutePath().normalize();

        if (!path.startsWith(root)) {
            throw new SecurityException("Path traversal forbidden: " + filePath);
        }

        if (!Files.isDirectory(root) || !Files.exists(path)) {
            throw new FileNotFoundException("VoiceXML file not found: " + filePath);
        }

        Path realRoot = root.toRealPath();
        Path realPath = path.toRealPath();
        if (!realPath.startsWith(realRoot)) {
            throw new SecurityException("Symlink path traversal forbidden: " + filePath);
        }
        if (!Files.isRegularFile(realPath)) {
            throw new FileNotFoundException("VoiceXML file not found: " + filePath);
        }

        int maxDocSize = config.getMaxDocumentSizeBytes();
        long size = Files.size(realPath);
        if (size > maxDocSize) {
            throw new IllegalArgumentException("VoiceXML file exceeds maximum allowed size (" + maxDocSize + " bytes)");
        }

        return Files.readString(realPath, StandardCharsets.UTF_8);
    }

    private String loadRawFromHttp(String urlString) throws Exception {
        if (!config.isHttpEnabled()) {
            throw new SecurityException("HTTP loading disabled by vxml.http-enabled=false");
        }

        URI uri = URI.create(urlString);
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("Invalid HTTP URL host: " + urlString);
        }

        if (!config.getAllowedHosts().isEmpty() && !config.getAllowedHosts().contains(host.toLowerCase())) {
            throw new SecurityException("Host not in allowed hosts list: " + host);
        }

        if (config.isSsrfProtectionEnabled()) {
            NetworkAddressGuard.assertPublicHost(host);
        }

        URL url = uri.toURL();
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(config.getHttpConnectTimeoutMs());
        conn.setReadTimeout(config.getHttpReadTimeoutMs());
        conn.setRequestProperty("Accept", "application/voicexml+xml, text/xml, application/xml, */*");

        int responseCode = conn.getResponseCode();
        if (responseCode == 404) {
            throw new FileNotFoundException("Remote VoiceXML document not found: " + urlString);
        }
        if (responseCode >= 300 && responseCode < 400) {
            throw new SecurityException("HTTP redirects are not followed for security: " + responseCode);
        }
        if (responseCode != 200) {
            throw new IllegalArgumentException("HTTP error " + responseCode + " loading VoiceXML: " + urlString);
        }

        int maxDocSize = config.getMaxDocumentSizeBytes();
        try (InputStream in = conn.getInputStream();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int read;
            int total = 0;
            while ((read = in.read(buf)) != -1) {
                total += read;
                if (total > maxDocSize) {
                    throw new IllegalArgumentException("Remote VoiceXML document exceeds maximum size: " + maxDocSize);
                }
                out.write(buf, 0, read);
            }
            return out.toString(StandardCharsets.UTF_8);
        } finally {
            conn.disconnect();
        }
    }



    /**
     * Resolves a target URI relative to a base VoiceXML URI.
     */
    public String resolveUri(String baseUri, String targetUri) {
        if (targetUri == null || targetUri.isBlank()) {
            return baseUri;
        }
        String cleanTarget = targetUri.trim();
        if (cleanTarget.startsWith("#")) {
            String base = (baseUri != null) ? baseUri.split("#")[0] : "";
            return base + cleanTarget;
        }
        if (cleanTarget.startsWith("http://") || cleanTarget.startsWith("https://")
                || cleanTarget.startsWith("file://") || cleanTarget.startsWith("classpath:")
                || cleanTarget.startsWith("inline:")) {
            return cleanTarget;
        }
        if (baseUri != null && !baseUri.isBlank()) {
            int lastSlash = baseUri.lastIndexOf('/');
            if (lastSlash != -1) {
                return baseUri.substring(0, lastSlash + 1) + cleanTarget;
            }
        }
        return cleanTarget;
    }
}
