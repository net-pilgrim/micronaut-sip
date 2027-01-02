package net.pilgrim.sip.client;

import net.pilgrim.sip.annotation.OnRegister;
import net.pilgrim.sip.annotation.SipController;
import net.pilgrim.sip.config.SipRegistrationConfiguration;
import net.pilgrim.sip.config.SipServerConfiguration;
import net.pilgrim.sip.model.SipHeaders;
import net.pilgrim.sip.model.SipRequest;
import net.pilgrim.sip.model.SipResponse;
import net.pilgrim.sip.model.SipTransport;
import net.pilgrim.sip.router.SipDispatcher;
import net.pilgrim.sip.session.SipSessionManager;
import net.pilgrim.sip.transport.SipNettyServer;
import net.pilgrim.sip.transport.SipResponseRouter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class SipAutoRegistrarTest {

    private SipNettyServer registrarServer;
    private SipNettyServer serviceServer;
    private ReactiveSipClient serviceClient;
    private SipAutoRegistrar autoRegistrar;

    @AfterEach
    void tearDown() {
        if (autoRegistrar != null) autoRegistrar.stop();
        if (serviceClient != null) serviceClient.shutdown();
        if (serviceServer != null) serviceServer.stop();
        if (registrarServer != null) registrarServer.stop();
    }

    @SipController
    static class TestRegistrarController {
        final Map<String, String> bindings = new ConcurrentHashMap<>();
        final CountDownLatch registeredLatch = new CountDownLatch(2);
        final CountDownLatch deregisteredLatch = new CountDownLatch(2);

        @OnRegister
        public Mono<SipResponse> onRegister(SipRequest request) {
            String to = request.getTo();
            String user = to != null && to.contains("sip:") && to.contains("@")
                    ? to.substring(to.indexOf("sip:") + 4, to.indexOf('@'))
                    : "";
            String expires = request.getHeaders().get(SipHeaders.EXPIRES);
            if ("0".equals(expires)) {
                bindings.remove(user);
                deregisteredLatch.countDown();
            } else {
                bindings.put(user, request.getContact());
                registeredLatch.countDown();
            }
            SipResponse ok = SipResponse.ok(request);
            ok.getHeaders().set(SipHeaders.EXPIRES, expires != null ? expires : "60");
            return Mono.just(ok);
        }
    }

    @Test
    void registersAllUsersAndDeregistersOnStop() throws Exception {
        SipServerConfiguration regCfg = new SipServerConfiguration();
        regCfg.setUdpHost("127.0.0.1");
        regCfg.setUdpPort(0);
        regCfg.setTcpEnabled(false);

        TestRegistrarController registrarController = new TestRegistrarController();
        SipDispatcher regDispatcher = new SipDispatcher(null, new SipSessionManager(regCfg), regCfg);
        regDispatcher.registerController(registrarController);
        registrarServer = new SipNettyServer(regCfg, regDispatcher, new SipResponseRouter());
        registrarServer.start();

        SipServerConfiguration svcCfg = new SipServerConfiguration();
        svcCfg.setUdpHost("127.0.0.1");
        svcCfg.setUdpPort(0);
        svcCfg.setTcpEnabled(false);
        svcCfg.setAdvertisedIp("127.0.0.1");

        SipResponseRouter svcRouter = new SipResponseRouter();
        serviceServer = new SipNettyServer(svcCfg, new SipDispatcher(null, new SipSessionManager(svcCfg), svcCfg), svcRouter);
        serviceServer.start();
        serviceClient = new ReactiveSipClient(serviceServer, svcRouter, svcCfg);

        SipRegistrationConfiguration regClientCfg = new SipRegistrationConfiguration();
        regClientCfg.setEnabled(true);
        regClientCfg.setRegistrarUri("sip:127.0.0.1:" + registrarServer.getUdpPort());
        regClientCfg.setDomain("sip.local");
        regClientCfg.setUsers(List.of("annc", "vxml"));
        regClientCfg.setTransport(SipTransport.UDP);
        regClientCfg.setExpiresSeconds(60);

        autoRegistrar = new SipAutoRegistrar(regClientCfg, serviceClient, serviceServer);
        autoRegistrar.start();

        assertTrue(registrarController.registeredLatch.await(5, TimeUnit.SECONDS), "Both AoRs must register with proxy");
        long deadline = System.currentTimeMillis() + 3000;
        while (!autoRegistrar.isAllRegistered() && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
        }
        assertTrue(autoRegistrar.isAllRegistered());
        assertTrue(registrarController.bindings.get("annc").contains("sip:annc@127.0.0.1:" + serviceServer.getUdpPort()));
        assertTrue(registrarController.bindings.get("vxml").contains("sip:vxml@127.0.0.1:" + serviceServer.getUdpPort()));

        autoRegistrar.stop();
        assertTrue(registrarController.deregisteredLatch.await(5, TimeUnit.SECONDS), "Both AoRs must deregister with Expires: 0 on stop");
        assertTrue(registrarController.bindings.isEmpty());
    }

    @Test
    void explicitTimerOverridesSurviveRequestTimeoutSetter() {
        SipServerConfiguration cfg = new SipServerConfiguration();
        cfg.setTimerBDelayMs(15000);
        cfg.setTimerFDelayMs(12000);
        cfg.setRequestTimeoutMs(5000);

        assertEquals(5000, cfg.getRequestTimeoutMs());
        assertEquals(15000, cfg.getTimerBDelayMs());
        assertEquals(12000, cfg.getTimerFDelayMs());
    }
}
