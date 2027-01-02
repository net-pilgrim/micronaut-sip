package net.pilgrim.sip.client;

import io.micronaut.context.annotation.Context;
import io.micronaut.context.annotation.Requires;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import net.pilgrim.sip.config.SipRegistrationConfiguration;
import net.pilgrim.sip.model.SipTransport;
import net.pilgrim.sip.model.SipUri;
import net.pilgrim.sip.transport.SipNettyServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Automatically registers configured SIP service AoRs with a SIP registrar/proxy
 * on startup, periodically refreshes bindings before expiry, and deregisters on shutdown.
 */
@Singleton
@Context
@Requires(property = "sip.registration.enabled", value = "true")
public class SipAutoRegistrar {

    private static final Logger LOG = LoggerFactory.getLogger(SipAutoRegistrar.class);

    private final SipRegistrationConfiguration config;
    private final ReactiveSipClient sipClient;
    private final SipNettyServer sipServer;
    private final ScheduledExecutorService scheduler;
    private final Map<String, RegistrationEntry> entries = new ConcurrentHashMap<>();
    private final AtomicBoolean stopping = new AtomicBoolean(false);

    @Inject
    public SipAutoRegistrar(SipRegistrationConfiguration config,
                            ReactiveSipClient sipClient,
                            SipNettyServer sipServer) {
        this.config = config;
        this.sipClient = sipClient;
        this.sipServer = sipServer;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "sip-auto-registrar");
            t.setDaemon(true);
            return t;
        });
    }

    @PostConstruct
    public void start() {
        List<String> users = config.getUsers().stream()
                .filter(u -> u != null && !u.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
        if (users.isEmpty()) {
            LOG.warn("sip.registration.enabled=true but sip.registration.users is empty; skipping registration");
            return;
        }
        for (String user : users) {
            RegistrationEntry entry = new RegistrationEntry(user);
            entries.put(user, entry);
            scheduler.execute(() -> registerUser(entry));
        }
    }

    private void registerUser(RegistrationEntry entry) {
        if (stopping.get()) {
            return;
        }
        try {
            InetSocketAddress registrarAddr = resolveRegistrarAddress();
            String domain = resolveDomain(registrarAddr);
            SipTransport transport = config.getTransport();
            String contactUri = buildContactUri(entry.user, transport);
            int expires = Math.max(10, config.getExpiresSeconds());
            long cseq = entry.cseq.incrementAndGet();

            sipClient.sendRegister(domain, entry.user, contactUri, expires,
                            entry.callId, cseq, entry.fromTag, transport, registrarAddr)
                    .timeout(Duration.ofSeconds(5))
                    .subscribe(
                            response -> {
                                if (response.isSuccess()) {
                                    entry.registered = true;
                                    int effectiveExpires = parseExpires(response.getHeaders().get("Expires"), expires);
                                    int margin = Math.min(config.getRefreshMarginSeconds(), effectiveExpires / 2);
                                    long nextDelay = Math.max(5L, effectiveExpires - Math.max(1, margin));
                                    LOG.info("Registered sip:{}@{} -> {} (expires={}s, refresh in {}s)",
                                            entry.user, domain, contactUri, effectiveExpires, nextDelay);
                                    scheduleNext(entry, nextDelay);
                                } else {
                                    entry.registered = false;
                                    LOG.warn("REGISTER sip:{}@{} rejected with {} {}; retrying in {}s",
                                            entry.user, domain, response.getStatusCode(),
                                            response.getReasonPhrase(), retryDelaySeconds());
                                    scheduleNext(entry, retryDelaySeconds());
                                }
                            },
                            error -> {
                                entry.registered = false;
                                LOG.warn("REGISTER sip:{}@{} to {} failed: {}; retrying in {}s",
                                        entry.user, domain, registrarAddr, error.getMessage(), retryDelaySeconds());
                                scheduleNext(entry, retryDelaySeconds());
                            }
                    );
        } catch (Exception e) {
            entry.registered = false;
            LOG.warn("Failed preparing REGISTER for '{}': {}; retrying in {}s",
                    entry.user, e.getMessage(), retryDelaySeconds());
            scheduleNext(entry, retryDelaySeconds());
        }
    }

    private void scheduleNext(RegistrationEntry entry, long delaySeconds) {
        if (!stopping.get() && !scheduler.isShutdown()) {
            scheduler.schedule(() -> registerUser(entry), delaySeconds, TimeUnit.SECONDS);
        }
    }

    @PreDestroy
    public void stop() {
        if (!stopping.compareAndSet(false, true)) {
            return;
        }
        scheduler.shutdownNow();
        // Best-effort RFC 3261 §10.2.2 deregistration (Expires: 0)
        try {
            InetSocketAddress registrarAddr = resolveRegistrarAddress();
            String domain = resolveDomain(registrarAddr);
            SipTransport transport = config.getTransport();
            for (RegistrationEntry entry : entries.values()) {
                if (!entry.registered) {
                    continue;
                }
                String contactUri = buildContactUri(entry.user, transport);
                long cseq = entry.cseq.incrementAndGet();
                try {
                    sipClient.sendRegister(domain, entry.user, contactUri, 0,
                                    entry.callId, cseq, entry.fromTag, transport, registrarAddr)
                            .block(Duration.ofSeconds(2));
                    LOG.info("Deregistered sip:{}@{}", entry.user, domain);
                } catch (Exception e) {
                    LOG.debug("Best-effort deregister for sip:{}@{} failed: {}", entry.user, domain, e.getMessage());
                }
                entry.registered = false;
            }
        } catch (Exception e) {
            LOG.debug("Skipping deregistration on shutdown: {}", e.getMessage());
        }
    }

    public boolean isAllRegistered() {
        return !entries.isEmpty() && entries.values().stream().allMatch(e -> e.registered);
    }

    public Map<String, Boolean> getRegistrationStates() {
        Map<String, Boolean> states = new ConcurrentHashMap<>();
        entries.forEach((k, v) -> states.put(k, v.registered));
        return Collections.unmodifiableMap(states);
    }

    InetSocketAddress resolveRegistrarAddress() {
        String raw = config.getRegistrarUri();
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException("sip.registration.registrar-uri must be configured");
        }
        SipUri uri = SipUri.parse(raw.trim());
        int defaultPort = config.getTransport() == SipTransport.TLS ? 5061 : 5060;
        int port = uri.getPort() > 0 ? uri.getPort() : defaultPort;
        return new InetSocketAddress(uri.getHost(), port);
    }

    String resolveDomain(InetSocketAddress registrarAddr) {
        if (config.getDomain() != null && !config.getDomain().isBlank()) {
            return config.getDomain().trim();
        }
        return registrarAddr.getHostString();
    }

    String buildContactUri(String user, SipTransport transport) {
        String host = (config.getContactHost() != null && !config.getContactHost().isBlank())
                ? config.getContactHost().trim()
                : sipServer.getConfiguration().resolveAdvertisedIp();
        int port = config.getContactPort() > 0 ? config.getContactPort() : resolveServerPort(transport);
        String scheme = transport == SipTransport.TLS ? "sips" : "sip";
        String transportParam = (transport != null && transport != SipTransport.UDP && transport != SipTransport.TLS)
                ? ";transport=" + transport.name().toLowerCase(Locale.ROOT)
                : "";
        return "<" + scheme + ":" + user + "@" + host + ":" + port + transportParam + ">";
    }

    private int resolveServerPort(SipTransport transport) {
        return switch (transport) {
            case TCP -> sipServer.getTcpPort() > 0 ? sipServer.getTcpPort() : sipServer.getConfiguration().getTcpPort();
            case TLS -> sipServer.getTlsPort() > 0 ? sipServer.getTlsPort() : sipServer.getConfiguration().getTlsPort();
            default -> sipServer.getUdpPort() > 0 ? sipServer.getUdpPort() : sipServer.getConfiguration().getUdpPort();
        };
    }

    private long retryDelaySeconds() {
        return Math.max(1L, config.getRetryDelaySeconds());
    }

    private static int parseExpires(String headerValue, int fallback) {
        if (headerValue == null || headerValue.isBlank()) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(headerValue.trim());
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static final class RegistrationEntry {
        final String user;
        final String callId;
        final String fromTag;
        final AtomicLong cseq = new AtomicLong(0);
        volatile boolean registered = false;

        RegistrationEntry(String user) {
            this.user = user;
            this.callId = "autoreg-" + user + "-" + UUID.randomUUID().toString().substring(0, 8);
            this.fromTag = "reg-" + UUID.randomUUID().toString().substring(0, 8);
        }
    }
}
