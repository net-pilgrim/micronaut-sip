package net.pilgrim.vxml.storage;

import com.sun.net.httpserver.HttpServer;
import net.pilgrim.vxml.config.VxmlConfiguration;
import net.pilgrim.vxml.grammar.srgs.SrgsXmlParser;
import net.pilgrim.vxml.loader.VxmlDocumentLoader;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class HttpProtocolHandlerTest {

    @Test
    void testHttpDisabledByDefaultInHttpProtocolHandler() {
        HttpProtocolHandler handler = new HttpProtocolHandler();
        SecurityException ex = assertThrows(SecurityException.class,
                () -> handler.read(URI.create("http://example.com/audio.wav")));
        assertTrue(ex.getMessage().contains("vxml.http-enabled=false"));
    }

    @Test
    void testAllowedHostsAndSsrfBlockingWhenHttpEnabled() {
        VxmlConfiguration cfg = new VxmlConfiguration();
        cfg.setHttpEnabled(true);
        cfg.setAllowedHosts(List.of("cdn.example.com"));
        HttpProtocolHandler handler = new HttpProtocolHandler(cfg);

        assertThrows(SecurityException.class, () -> handler.read(URI.create("http://evil.example.org/audio.wav")));

        VxmlConfiguration ssrfCfg = new VxmlConfiguration();
        ssrfCfg.setHttpEnabled(true);
        ssrfCfg.setSsrfProtectionEnabled(true);
        HttpProtocolHandler ssrfHandler = new HttpProtocolHandler(ssrfCfg);

        assertThrows(SecurityException.class, () -> ssrfHandler.read(URI.create("http://127.0.0.1/audio.wav")));
        assertThrows(SecurityException.class, () -> ssrfHandler.read(URI.create("http://169.254.169.254/latest/meta-data/")));
        assertThrows(SecurityException.class, () -> ssrfHandler.read(URI.create("http://[::1]/audio.wav")));
    }

    @Test
    void testNetworkAddressGuardRestrictedIps() throws Exception {
        // Core loopback / CGNAT / ULA / IPv4-mapped
        assertTrue(NetworkAddressGuard.isRestrictedIp(InetAddress.getByName("127.0.0.1")));
        assertTrue(NetworkAddressGuard.isRestrictedIp(InetAddress.getByName("100.64.0.1")));
        assertTrue(NetworkAddressGuard.isRestrictedIp(InetAddress.getByName("::ffff:127.0.0.1")));
        assertTrue(NetworkAddressGuard.isRestrictedIp(InetAddress.getByName("fc00::1")));

        // Issue #14 expanded IPv4 reserved/benchmarking & IPv6 tunneling ranges
        assertTrue(NetworkAddressGuard.isRestrictedIp(InetAddress.getByName("192.0.0.1")));
        assertTrue(NetworkAddressGuard.isRestrictedIp(InetAddress.getByName("198.18.0.1")));
        assertTrue(NetworkAddressGuard.isRestrictedIp(InetAddress.getByName("198.19.255.254")));
        assertTrue(NetworkAddressGuard.isRestrictedIp(InetAddress.getByName("240.0.0.1")));
        assertTrue(NetworkAddressGuard.isRestrictedIp(InetAddress.getByName("64:ff9b::127.0.0.1")));
        assertTrue(NetworkAddressGuard.isRestrictedIp(InetAddress.getByName("2002:0a00:0001::1")));
        assertTrue(NetworkAddressGuard.isRestrictedIp(InetAddress.getByName("2001:0000:4136:e378::1")));

        // Public addresses allowed
        assertFalse(NetworkAddressGuard.isRestrictedIp(InetAddress.getByName("8.8.8.8")));
        assertFalse(NetworkAddressGuard.isRestrictedIp(InetAddress.getByName("2606:4700:4700::1111")));
    }

    @Test
    void testPinnedHttpFetchHandlesFixedChunkedRedirectAndMaxBytes() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/fixed", exchange -> {
            byte[] payload = "hello-pinned".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });
        server.createContext("/chunked", exchange -> {
            exchange.sendResponseHeaders(200, 0); // chunked transfer encoding
            try (OutputStream os = exchange.getResponseBody()) {
                os.write("chunk-1-".getBytes(StandardCharsets.UTF_8));
                os.flush();
                os.write("chunk-2".getBytes(StandardCharsets.UTF_8));
            }
        });
        server.createContext("/redirect", exchange -> {
            exchange.getResponseHeaders().add("Location", "http://169.254.169.254/latest/meta-data/");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            VxmlConfiguration cfg = new VxmlConfiguration();
            cfg.setHttpEnabled(true);
            cfg.setSsrfProtectionEnabled(false); // loopback test server
            cfg.setMaxDocumentSizeBytes(1024);
            HttpProtocolHandler handler = new HttpProtocolHandler(cfg);

            assertEquals("hello-pinned", new String(handler.read(URI.create("http://127.0.0.1:" + port + "/fixed")), StandardCharsets.UTF_8));
            assertEquals("chunk-1-chunk-2", new String(handler.read(URI.create("http://127.0.0.1:" + port + "/chunked")), StandardCharsets.UTF_8));
            assertThrows(SecurityException.class, () -> handler.read(URI.create("http://127.0.0.1:" + port + "/redirect")));

            // Enforce max-bytes cap
            assertThrows(IOException.class, () -> NetworkAddressGuard.fetchPinned(
                    URI.create("http://127.0.0.1:" + port + "/fixed"), false, 2000, 2000, 5, Map.of()));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void testClasspathAllowlistBlocksArbitraryResourcesAndTraversal() {
        ClasspathProtocolHandler cpHandler = new ClasspathProtocolHandler();
        assertThrows(SecurityException.class, () -> cpHandler.read(URI.create("classpath:application.properties")));
        assertThrows(SecurityException.class, () -> cpHandler.read(URI.create("classpath:prompts/../application.properties")));
        assertThrows(SecurityException.class, () -> cpHandler.read(URI.create("classpath:/META-INF/MANIFEST.MF")));

        VxmlDocumentLoader loader = new VxmlDocumentLoader();
        assertThrows(SecurityException.class, () -> loader.loadRawContent("classpath:application.properties"));
        assertThrows(SecurityException.class, () -> loader.loadRawContent("classpath:vxml/../application.properties"));
    }

    @Test
    void testSrgsXmlParserBlocksXxeDoctype() {
        SrgsXmlParser parser = new SrgsXmlParser();
        String xxe = "<?xml version=\"1.0\"?><!DOCTYPE foo [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><grammar root=\"r\"><rule id=\"r\">&xxe;</rule></grammar>";
        assertThrows(Exception.class, () -> parser.parse(xxe));
    }

    @Test
    void testReadBounded() throws Exception {
        ByteArrayInputStream bais2 = new ByteArrayInputStream(new byte[1024]);
        assertThrows(IOException.class, () -> HttpProtocolHandler.readBounded(bais2, 512));

        ByteArrayInputStream bais3 = new ByteArrayInputStream(new byte[100]);
        byte[] exact = HttpProtocolHandler.readBounded(bais3, 512);
        assertEquals(100, exact.length);
    }
}
