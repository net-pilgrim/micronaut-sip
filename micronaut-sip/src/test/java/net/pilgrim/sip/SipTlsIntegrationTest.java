package net.pilgrim.sip;

import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslHandler;
import net.pilgrim.sip.annotation.OnMessage;
import net.pilgrim.sip.annotation.OnRegister;
import net.pilgrim.sip.annotation.SipController;
import net.pilgrim.sip.client.ReactiveSipClient;
import net.pilgrim.sip.config.SipServerConfiguration;
import net.pilgrim.sip.dns.DefaultSipDnsResolver;
import net.pilgrim.sip.model.*;
import net.pilgrim.sip.router.SipDispatcher;
import net.pilgrim.sip.security.SipSslContextFactory;
import net.pilgrim.sip.session.SipSessionManager;
import net.pilgrim.sip.transport.SipNettyServer;
import net.pilgrim.sip.transport.SipResponseRouter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Mono;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class SipTlsIntegrationTest {

    private SipNettyServer server;
    private ReactiveSipClient client;
    private SipResponseRouter responseRouter;
    private DefaultSipDnsResolver dnsResolver;
    private TlsTestController controller;
    private SipServerConfiguration config;

    @SipController
    static class TlsTestController {
        final AtomicReference<SipRequest> lastReceivedRequest = new AtomicReference<>();

        @OnRegister
        public Mono<SipResponse> onRegister(SipRequest req) {
            lastReceivedRequest.set(req);
            SipResponse resp = SipResponse.ok(req);
            resp.getHeaders().set("X-Secure-Transport", req.getTransport() != null ? req.getTransport().name() : "UNKNOWN");
            return Mono.just(resp);
        }

        @OnMessage
        public Mono<SipResponse> onMessage(SipRequest req) {
            lastReceivedRequest.set(req);
            return Mono.just(SipResponse.ok(req));
        }
    }

    @BeforeEach
    void setUp() {
        config = new SipServerConfiguration();
        // Bind to ephemeral ports for test isolation
        config.setUdpPort(0);
        config.setTcpPort(0);
        config.setTlsEnabled(true);
        config.setTlsPort(0);
        config.setTlsHost("127.0.0.1");
        config.setTrustAll(true);
        config.setAllowSelfSigned(true);

        responseRouter = new SipResponseRouter();
        SipSessionManager sessionManager = new SipSessionManager(config);
        SipDispatcher dispatcher = new SipDispatcher(null, sessionManager, config);
        controller = new TlsTestController();
        dispatcher.registerController(controller);

        server = new SipNettyServer(config, dispatcher, responseRouter);
        server.start();

        dnsResolver = new DefaultSipDnsResolver();
        client = new ReactiveSipClient(server, responseRouter, config, dnsResolver);
    }

    @AfterEach
    void tearDown() {
        if (client != null) {
            client.shutdown();
        }
        if (dnsResolver != null) {
            dnsResolver.shutdown();
        }
        if (server != null) {
            server.stop();
        }
    }

    @Test
    void testDirectSipOverTlsCommunication() {
        assertTrue(server.isTlsActive(), "SIP TLS server listener must be active");
        int tlsPort = server.getTlsPort();
        assertTrue(tlsPort > 0, "TLS bound port must be allocated");

        InetSocketAddress tlsTarget = new InetSocketAddress("127.0.0.1", tlsPort);

        SipRequest registerReq = SipRequest.builder(SipMethod.REGISTER, "sip:127.0.0.1:" + tlsPort)
                .from("<sip:alice@127.0.0.1:" + tlsPort + ">;tag=tls-tag-1")
                .to("<sip:alice@127.0.0.1:" + tlsPort + ">")
                .callId("tls-test-" + UUID.randomUUID())
                .transport(SipTransport.TLS)
                .build();

        SipResponse response = client.send(registerReq, tlsTarget, Duration.ofSeconds(5)).block();

        assertNotNull(response, "Response must not be null");
        assertEquals(200, response.getStatusCode(), "Should receive 200 OK over TLS");

        SipRequest received = controller.lastReceivedRequest.get();
        assertNotNull(received, "Server controller must have received the request");
        assertNotNull(received.getVia(), "Via header must be populated");
        assertTrue(received.getVia().startsWith("SIP/2.0/TLS"), "Via header must specify TLS transport: " + received.getVia());
    }

    @Test
    void testSipsDnsResolutionAndTlsDispatch() throws Exception {
        assertTrue(server.isTlsActive());
        int tlsPort = server.getTlsPort();

        String testDomain = "secure-sip.internal";
        InetAddress localAddr = InetAddress.getByName("127.0.0.1");
        dnsResolver.addStaticAddress("tls-gateway." + testDomain, localAddr);
        dnsResolver.addStaticNaptr(testDomain, 10, 10, "s", "SIPS+D2T", "", "_sips._tcp." + testDomain);
        dnsResolver.addStaticSrv("_sips._tcp." + testDomain, 10, 100, tlsPort, "tls-gateway." + testDomain);

        // Request with "sips:" scheme to test domain
        SipRequest messageReq = SipRequest.builder(SipMethod.MESSAGE, "sips:bob@" + testDomain)
                .from("<sips:alice@" + testDomain + ">;tag=sips-dns-tag")
                .to("<sips:bob@" + testDomain + ">")
                .callId("sips-dns-" + UUID.randomUUID())
                .body("Secured message via RFC 3263 DNS + TLS", "text/plain")
                .build();

        // Send without explicit destination socket -> should resolve via NAPTR -> SRV -> A over TLS
        SipResponse response = client.send(messageReq, Duration.ofSeconds(5)).block();

        assertNotNull(response);
        assertEquals(200, response.getStatusCode());

        SipRequest received = controller.lastReceivedRequest.get();
        assertNotNull(received);
        assertTrue(received.getVia().contains("SIP/2.0/TLS"));
        assertEquals("Secured message via RFC 3263 DNS + TLS", received.getBodyAsString());
    }

    @Test
    void testSendOneWayOverTls() throws Exception {
        assertTrue(server.isTlsActive());
        int tlsPort = server.getTlsPort();
        InetSocketAddress tlsTarget = new InetSocketAddress("127.0.0.1", tlsPort);

        SipRequest notifyReq = SipRequest.builder(SipMethod.MESSAGE, "sip:127.0.0.1:" + tlsPort)
                .from("<sip:alice@127.0.0.1:" + tlsPort + ">;tag=oneway-tag")
                .to("<sip:bob@127.0.0.1:" + tlsPort + ">")
                .callId("oneway-tls-" + UUID.randomUUID())
                .cseq(1, SipMethod.MESSAGE)
                .via("SIP/2.0/TLS 127.0.0.1:" + tlsPort + ";branch=z9hG4bK" + UUID.randomUUID().toString().replace("-", "").substring(0, 8))
                .transport(SipTransport.TLS)
                .build();

        client.sendOneWay(notifyReq, tlsTarget);

        // Allow Netty event loop to process the incoming connection and dispatch
        Thread.sleep(300);

        SipRequest received = controller.lastReceivedRequest.get();
        assertNotNull(received, "Server controller should receive one-way message");
        assertEquals(SipMethod.MESSAGE, received.getMethod());
    }

    @Test
    void testServerFailsFastWithoutKeystoreUnlessSelfSignedOptIn() {
        SipServerConfiguration strictConfig = new SipServerConfiguration();
        strictConfig.setTlsEnabled(true);
        assertFalse(strictConfig.isAllowSelfSigned());

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> SipSslContextFactory.createServerSslContext(strictConfig));
        assertTrue(ex.getMessage().contains("allow-self-signed"));
    }

    @Test
    void testTlsProtocolsRestrictedToTls12AndTls13() {
        SipServerConfiguration clientCfg = new SipServerConfiguration();
        SslContext clientCtx = SipSslContextFactory.createClientSslContext(clientCfg);
        SslHandler handler = SipSslContextFactory.newClientSslHandler(
                clientCtx, UnpooledByteBufAllocator.DEFAULT, "example.com", 5061, false);

        Set<String> enabled = Set.of(handler.engine().getEnabledProtocols());
        assertFalse(enabled.isEmpty());
        assertTrue(Set.of("TLSv1.2", "TLSv1.3").containsAll(enabled),
                "Only TLSv1.2 and TLSv1.3 may be enabled, got: " + enabled);
        assertEquals("HTTPS", handler.engine().getSSLParameters().getEndpointIdentificationAlgorithm());
    }

    @Test
    void testUntrustedServerCertificateRejectedWhenTrustAllFalse() {
        SipServerConfiguration strictClientCfg = new SipServerConfiguration();
        strictClientCfg.setTrustAll(false);
        strictClientCfg.setRequestTimeoutMs(1500);

        SipResponseRouter strictRouter = new SipResponseRouter();
        ReactiveSipClient strictClient = new ReactiveSipClient(server, strictRouter, strictClientCfg, dnsResolver);
        try {
            int tlsPort = server.getTlsPort();
            SipRequest req = buildTlsMessage(tlsPort);
            Exception ex = assertThrows(Exception.class, () ->
                    strictClient.send(req, new InetSocketAddress("127.0.0.1", tlsPort), Duration.ofSeconds(2)).block());
            assertFalse(ex instanceof NullPointerException, "Expected TLS rejection, not NPE: " + ex);
        } finally {
            strictClient.shutdown();
        }
    }

    @Test
    void testHostnameMismatchRejectedAndMatchingSanAccepted(@TempDir Path tempDir) throws Exception {
        String pwd = "changeit";
        Path wrongKs = tempDir.resolve("wrong-host.p12");
        Path wrongCert = tempDir.resolve("wrong-host.cer");
        Path wrongTs = tempDir.resolve("wrong-trust.p12");
        generateKeystoreAndTruststore(wrongKs, wrongCert, wrongTs, "CN=other.example.com", "DNS:other.example.com", pwd);

        Path goodKs = tempDir.resolve("good-host.p12");
        Path goodCert = tempDir.resolve("good-host.cer");
        Path goodTs = tempDir.resolve("good-trust.p12");
        generateKeystoreAndTruststore(goodKs, goodCert, goodTs, "CN=127.0.0.1", "IP:127.0.0.1", pwd);

        // 1. Server presents a trusted cert whose SAN does NOT match 127.0.0.1 -> must fail hostname verification
        SipNettyServer mismatchServer = startTlsServer(wrongKs, pwd, null, false);
        ReactiveSipClient mismatchClient = createTlsClient(mismatchServer, wrongTs, pwd, null, null);
        try {
            int port = mismatchServer.getTlsPort();
            Exception ex = assertThrows(Exception.class, () ->
                    mismatchClient.send(buildTlsMessage(port), new InetSocketAddress("127.0.0.1", port), Duration.ofSeconds(2)).block());
            assertFalse(ex instanceof NullPointerException, "Expected hostname mismatch rejection, not NPE: " + ex);
        } finally {
            mismatchClient.shutdown();
            mismatchServer.stop();
        }

        // 2. Server presents a trusted cert with SAN IP:127.0.0.1 -> succeeds
        SipNettyServer matchServer = startTlsServer(goodKs, pwd, null, false);
        ReactiveSipClient matchClient = createTlsClient(matchServer, goodTs, pwd, null, null);
        try {
            int port = matchServer.getTlsPort();
            SipResponse resp = matchClient.send(buildTlsMessage(port), new InetSocketAddress("127.0.0.1", port), Duration.ofSeconds(3)).block();
            assertNotNull(resp);
            assertEquals(200, resp.getStatusCode());
        } finally {
            matchClient.shutdown();
            matchServer.stop();
        }
    }

    @Test
    void testMutualTlsRequiresTrustedClientCertificate(@TempDir Path tempDir) throws Exception {
        String pwd = "changeit";
        Path serverKs = tempDir.resolve("mtls-server.p12");
        Path serverCert = tempDir.resolve("mtls-server.cer");
        Path clientTs = tempDir.resolve("mtls-client-trust.p12");
        generateKeystoreAndTruststore(serverKs, serverCert, clientTs, "CN=127.0.0.1", "IP:127.0.0.1", pwd);

        Path clientKs = tempDir.resolve("mtls-client.p12");
        Path clientCert = tempDir.resolve("mtls-client.cer");
        Path serverTs = tempDir.resolve("mtls-server-trust.p12");
        generateKeystoreAndTruststore(clientKs, clientCert, serverTs, "CN=sip-client", "DNS:sip-client.local", pwd);

        SipNettyServer mtlsServer = startTlsServer(serverKs, pwd, serverTs, true);
        ReactiveSipClient noCertClient = createTlsClient(mtlsServer, clientTs, pwd, null, null);
        ReactiveSipClient certClient = createTlsClient(mtlsServer, clientTs, pwd, clientKs, pwd);
        try {
            int port = mtlsServer.getTlsPort();

            // Client without certificate rejected by server (ClientAuth.REQUIRE)
            Exception ex = assertThrows(Exception.class, () ->
                    noCertClient.send(buildTlsMessage(port), new InetSocketAddress("127.0.0.1", port), Duration.ofSeconds(2)).block());
            assertFalse(ex instanceof NullPointerException, "Expected mTLS rejection, not NPE: " + ex);

            // Client with trusted certificate succeeds
            SipResponse resp = certClient.send(buildTlsMessage(port), new InetSocketAddress("127.0.0.1", port), Duration.ofSeconds(3)).block();
            assertNotNull(resp);
            assertEquals(200, resp.getStatusCode());
        } finally {
            noCertClient.shutdown();
            certClient.shutdown();
            mtlsServer.stop();
        }
    }

    private SipRequest buildTlsMessage(int tlsPort) {
        return SipRequest.builder(SipMethod.MESSAGE, "sip:127.0.0.1:" + tlsPort)
                .from("<sip:alice@127.0.0.1:" + tlsPort + ">;tag=tls-sec-tag")
                .to("<sip:bob@127.0.0.1:" + tlsPort + ">")
                .callId("tls-sec-" + UUID.randomUUID())
                .transport(SipTransport.TLS)
                .build();
    }

    private SipNettyServer startTlsServer(Path keyStore, String pwd, Path trustStore, boolean clientAuth) {
        SipServerConfiguration cfg = new SipServerConfiguration();
        cfg.setUdpEnabled(false);
        cfg.setTcpEnabled(false);
        cfg.setTlsEnabled(true);
        cfg.setTlsHost("127.0.0.1");
        cfg.setTlsPort(0);
        cfg.setKeyStorePath(keyStore.toString());
        cfg.setKeyStorePassword(pwd);
        cfg.setClientAuth(clientAuth);
        if (trustStore != null) {
            cfg.setTrustStorePath(trustStore.toString());
            cfg.setTrustStorePassword(pwd);
        }
        SipSessionManager sm = new SipSessionManager(cfg);
        SipDispatcher disp = new SipDispatcher(null, sm, cfg);
        disp.registerController(new TlsTestController());
        SipNettyServer srv = new SipNettyServer(cfg, disp, new SipResponseRouter());
        srv.start();
        return srv;
    }

    private ReactiveSipClient createTlsClient(SipNettyServer targetServer, Path trustStore, String trustPwd, Path keyStore, String keyPwd) {
        SipServerConfiguration cfg = new SipServerConfiguration();
        cfg.setTrustAll(false);
        cfg.setRequestTimeoutMs(1500);
        cfg.setTrustStorePath(trustStore.toString());
        cfg.setTrustStorePassword(trustPwd);
        if (keyStore != null) {
            cfg.setKeyStorePath(keyStore.toString());
            cfg.setKeyStorePassword(keyPwd);
        }
        return new ReactiveSipClient(targetServer, new SipResponseRouter(), cfg, dnsResolver);
    }

    private static void generateKeystoreAndTruststore(Path ks, Path cert, Path ts, String dname, String san, String pwd) throws Exception {
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        runKeytool(List.of(keytool, "-genkeypair", "-alias", "test", "-keyalg", "RSA", "-keysize", "2048",
                "-validity", "1", "-dname", dname, "-ext", "SAN=" + san,
                "-storetype", "PKCS12", "-keystore", ks.toString(), "-storepass", pwd, "-keypass", pwd));
        runKeytool(List.of(keytool, "-exportcert", "-alias", "test", "-rfc",
                "-storetype", "PKCS12", "-keystore", ks.toString(), "-storepass", pwd, "-file", cert.toString()));
        runKeytool(List.of(keytool, "-importcert", "-noprompt", "-alias", "test",
                "-storetype", "PKCS12", "-keystore", ts.toString(), "-storepass", pwd, "-file", cert.toString()));
    }

    private static void runKeytool(List<String> cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes());
        int exit = p.waitFor();
        assertEquals(0, exit, "keytool failed: " + output);
    }
}
