package net.pilgrim.sgw.scp;

import jakarta.annotation.PreDestroy;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import net.pilgrim.sgw.config.SignallingGatewayConfiguration;
import net.pilgrim.sgw.m3ua.M3uaClient;
import net.pilgrim.sgw.model.TcapComponent;
import net.pilgrim.sgw.model.TcapMessage;
import net.pilgrim.sgw.scp.sip.ScpSipClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * High-level Unified SCP Integration Service.
 * Provides unified IN query routing to external SCP simulators (e.g. Seagull)
 * across both TCAP-over-SIP and M3UA (SS7 SIGTRAN).
 */
@Singleton
public class ScpService {

    private static final Logger LOG = LoggerFactory.getLogger(ScpService.class);

    private final ScpSipClient scpSipClient;
    private final SignallingGatewayConfiguration config;
    private final ConcurrentHashMap<String, CompletableFuture<M3uaClient>> m3uaClients = new ConcurrentHashMap<>();

    @Inject
    public ScpService(ScpSipClient scpSipClient,
                      SignallingGatewayConfiguration config) {
        this.scpSipClient = scpSipClient;
        this.config = config != null ? config : new SignallingGatewayConfiguration();
    }

    /**
     * Queries the configured SCP (Seagull) via TCAP-over-SIP or M3UA SIGTRAN.
     */
    public Mono<TcapMessage> queryScp(int serviceKey, String calledParty, String callingParty) {
        if (!config.isScpEnabled()) {
            LOG.debug("External SCP is not enabled in configuration");
            return Mono.empty();
        }

        if (config.getScpProtocol() == SignallingGatewayConfiguration.ScpProtocol.M3UA) {
            return queryScpOverM3ua(serviceKey, calledParty, callingParty);
        } else {
            return scpSipClient.sendInitialDp(config.getScpTargetUri(), serviceKey, calledParty, callingParty);
        }
    }

    private Mono<TcapMessage> queryScpOverM3ua(int serviceKey, String calledParty, String callingParty) {
        return getOrConnectM3uaClient()
                .flatMap(client -> Mono.fromFuture(() -> client.sendInitialDp(serviceKey, calledParty, callingParty)));
    }

    /**
     * Connects asynchronously off the Netty EventLoop (never blocking inside ConcurrentHashMap.computeIfAbsent)
     * and evicts failed or closed clients so dead connections are never permanently cached.
     */
    private Mono<M3uaClient> getOrConnectM3uaClient() {
        return Mono.defer(() -> {
            String key = config.getScpM3uaHost() + ":" + config.getScpM3uaPort();
            CompletableFuture<M3uaClient> existing = m3uaClients.get(key);
            if (existing != null) {
                if (existing.isCompletedExceptionally()) {
                    m3uaClients.remove(key, existing);
                } else if (existing.isDone()) {
                    M3uaClient c = existing.getNow(null);
                    if (c != null && c.getState() != M3uaClient.State.CLOSED) {
                        return Mono.just(c);
                    }
                    m3uaClients.remove(key, existing);
                } else {
                    return Mono.fromFuture(existing);
                }
            }

            CompletableFuture<M3uaClient> connectFuture = new CompletableFuture<>();
            CompletableFuture<M3uaClient> raced = m3uaClients.putIfAbsent(key, connectFuture);
            if (raced != null) {
                return Mono.fromFuture(raced);
            }

            M3uaClient.Transport trans = "SCTP".equalsIgnoreCase(config.getScpM3uaTransport())
                    ? M3uaClient.Transport.SCTP
                    : M3uaClient.Transport.TCP;
            M3uaClient newClient = new M3uaClient(config.getScpM3uaHost(), config.getScpM3uaPort(), trans, 1, 2, 147, 146);
            long timeoutMs = config.getScpTimeoutMs() > 0 ? config.getScpTimeoutMs() : 3000L;
            newClient.setTransactionTimeoutMs(timeoutMs);

            Schedulers.boundedElastic().schedule(() -> newClient.start()
                    .orTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .whenComplete((ignored, err) -> {
                        if (err != null) {
                            LOG.error("Failed to start M3UA client to {}: {}", key, err.getMessage());
                            m3uaClients.remove(key, connectFuture);
                            newClient.close();
                            connectFuture.completeExceptionally(err);
                        } else {
                            connectFuture.complete(newClient);
                        }
                    }));

            return Mono.fromFuture(connectFuture);
        });
    }

    /**
     * Interprets the first actionable CAMEL instruction from an SCP response.
     */
    public ScpInstruction parseInstruction(TcapMessage response) {
        if (response == null || response.getComponents() == null || response.getComponents().isEmpty()) {
            return new ScpInstruction(ScpInstruction.Action.CONTINUE, null, 0);
        }

        for (TcapComponent comp : response.getComponents()) {
            String op = comp.getOperation() != null ? comp.getOperation().toLowerCase(Locale.ROOT) : "";
            var params = comp.getParameters() != null ? comp.getParameters() : java.util.Collections.<String, Object>emptyMap();

            switch (op) {
                case "connect" -> {
                    String dest = Objects.toString(params.get("destinationRoutingAddress"), "");
                    return new ScpInstruction(ScpInstruction.Action.CONNECT, dest, 0);
                }
                case "playannouncement" -> {
                    int msgId = params.get("messageId") instanceof Number n ? n.intValue() : 1;
                    return new ScpInstruction(ScpInstruction.Action.PLAY_ANNOUNCEMENT, String.valueOf(msgId), msgId);
                }
                case "releasecall" -> {
                    int cause = params.get("cause") instanceof Number n ? n.intValue() : 31;
                    return new ScpInstruction(ScpInstruction.Action.RELEASE_CALL, "cause=" + cause, cause);
                }
                case "continue" -> {
                    return new ScpInstruction(ScpInstruction.Action.CONTINUE, null, 0);
                }
            }
        }

        return new ScpInstruction(ScpInstruction.Action.CONTINUE, null, 0);
    }

    public record ScpInstruction(Action action, String target, int code) {
        public enum Action {
            CONNECT,
            PLAY_ANNOUNCEMENT,
            RELEASE_CALL,
            CONTINUE
        }
    }

    @PreDestroy
    public void cleanup() {
        for (CompletableFuture<M3uaClient> future : m3uaClients.values()) {
            M3uaClient client = future.isDone() && !future.isCompletedExceptionally() ? future.getNow(null) : null;
            if (client != null) {
                try {
                    client.close();
                } catch (Exception ignored) {}
            } else {
                future.cancel(true);
            }
        }
        m3uaClients.clear();
    }
}
