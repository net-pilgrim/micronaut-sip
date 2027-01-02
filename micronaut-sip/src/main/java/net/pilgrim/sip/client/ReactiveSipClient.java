package net.pilgrim.sip.client;

import io.micronaut.core.annotation.Nullable;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.handler.ssl.SslContext;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import net.pilgrim.sip.config.SipServerConfiguration;
import net.pilgrim.sip.dns.DefaultSipDnsResolver;
import net.pilgrim.sip.dns.SipDnsResolver;
import net.pilgrim.sip.dtmf.DtmfSignal;
import net.pilgrim.sip.model.*;
import net.pilgrim.sip.security.SipSslContextFactory;
import net.pilgrim.sip.transport.SipNettyServer;
import net.pilgrim.sip.transport.SipResponseRouter;
import net.pilgrim.sip.transport.strategy.ClientTransportContext;
import net.pilgrim.sip.transport.strategy.SipTransportRegistry;
import net.pilgrim.sip.transport.strategy.SipTransportStrategy;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Objects;

/**
 * High-level reactive client for sending SIP requests over UDP, TCP, or TLS (RFC 3261 SIPS / RFC 3263 DNS).
 * Delegates request construction ({@link SipClientRequestFactory}), UDP transactions
 * ({@link SipUdpClientTransaction}), and TCP/TLS stream transactions ({@link SipStreamClientTransaction})
 * to focused collaborators.
 */
@Singleton
public class ReactiveSipClient {

    private final SipNettyServer server;
    private final SipServerConfiguration configuration;
    private final SipDnsResolver dnsResolver;
    private final SslContext clientSslContext;
    private final SipTransportRegistry transportRegistry;
    private final EventLoopGroup clientTcpGroup = new NioEventLoopGroup(2);
    private final SipClientRequestFactory requestFactory;
    private final SipUdpClientTransaction udpTransaction;
    private final SipStreamClientTransaction streamTransaction;

    public ReactiveSipClient(SipNettyServer server,
                             SipResponseRouter responseRouter,
                             SipServerConfiguration configuration) {
        this(server, responseRouter, configuration, null, null);
    }

    public ReactiveSipClient(SipNettyServer server,
                             SipResponseRouter responseRouter,
                             SipServerConfiguration configuration,
                             @Nullable SipDnsResolver dnsResolver) {
        this(server, responseRouter, configuration, dnsResolver, null);
    }

    @Inject
    public ReactiveSipClient(SipNettyServer server,
                             SipResponseRouter responseRouter,
                             SipServerConfiguration configuration,
                             @Nullable SipDnsResolver dnsResolver,
                             @Nullable SipTransportRegistry transportRegistry) {
        this.server = server;
        this.configuration = configuration;
        this.dnsResolver = dnsResolver != null ? dnsResolver : new DefaultSipDnsResolver();
        this.clientSslContext = SipSslContextFactory.createClientSslContext(configuration);
        this.transportRegistry = transportRegistry != null ? transportRegistry
                : (server != null && server.getTransportRegistry() != null ? server.getTransportRegistry() : SipTransportRegistry.withDefaults());
        this.requestFactory = new SipClientRequestFactory(this.configuration, this.transportRegistry);
        this.udpTransaction = new SipUdpClientTransaction(this.server, responseRouter, this.configuration, this.requestFactory);
        this.streamTransaction = new SipStreamClientTransaction(
                this.clientTcpGroup, this.configuration, this.transportRegistry, this.requestFactory, this::getClientContext);
    }

    private ClientTransportContext getClientContext() {
        return new ClientTransportContext(configuration, clientTcpGroup, server.getParser(), server.getEncoder(), clientSslContext);
    }

    @PreDestroy
    public void shutdown() {
        clientTcpGroup.shutdownGracefully();
    }

    // ==========================================
    // Core Send Operations
    // ==========================================

    public Mono<SipResponse> send(SipRequest request, InetSocketAddress destination) {
        return send(request, destination, true, null);
    }

    public Mono<SipResponse> send(SipRequest request, InetSocketAddress destination, boolean autoPrepareHeaders) {
        return send(request, destination, autoPrepareHeaders, null);
    }

    public Mono<SipResponse> send(SipRequest request, InetSocketAddress destination, Duration timeout) {
        return send(request, destination, true, timeout);
    }

    public Mono<SipResponse> send(SipRequest request, InetSocketAddress destination, boolean autoPrepareHeaders, Duration timeout) {
        return sendWithProvisional(request, destination, autoPrepareHeaders, timeout)
                .filter(SipResponse::isFinal)
                .next();
    }

    public Flux<SipResponse> sendWithProvisional(SipRequest request, InetSocketAddress destination) {
        return sendWithProvisional(request, destination, true, null);
    }

    public Flux<SipResponse> sendWithProvisional(SipRequest request, InetSocketAddress destination, Duration timeout) {
        return sendWithProvisional(request, destination, true, timeout);
    }

    public Flux<SipResponse> sendWithProvisional(SipRequest request, InetSocketAddress destination, boolean autoPrepareHeaders) {
        return sendWithProvisional(request, destination, autoPrepareHeaders, null);
    }

    /**
     * Sends a SIP request resolving destination and transport via RFC 3263 DNS (NAPTR -&gt; SRV -&gt; A/AAAA).
     */
    public Mono<SipResponse> send(SipRequest request) {
        return send(request, true, null);
    }

    public Mono<SipResponse> send(SipRequest request, Duration timeout) {
        return send(request, true, timeout);
    }

    public Mono<SipResponse> send(SipRequest request, boolean autoPrepareHeaders, Duration timeout) {
        return sendWithProvisional(request, autoPrepareHeaders, timeout)
                .filter(SipResponse::isFinal)
                .next();
    }

    public Flux<SipResponse> sendWithProvisional(SipRequest request) {
        return sendWithProvisional(request, true, null);
    }

    public Flux<SipResponse> sendWithProvisional(SipRequest request, Duration timeout) {
        return sendWithProvisional(request, true, timeout);
    }

    public Flux<SipResponse> sendWithProvisional(SipRequest request, boolean autoPrepareHeaders, Duration timeout) {
        Objects.requireNonNull(request, "request");
        if (request.getUri() == null) {
            return Flux.error(new IllegalArgumentException("Request URI must not be null for DNS resolution"));
        }
        return dnsResolver.resolvePrimary(request.getUri())
                .flatMapMany(dest -> {
                    if (!request.isTransportExplicitlySet()
                            && request.getUri().getParameter("transport") == null
                            && request.getVia() == null) {
                        request.setTransport(dest.transport());
                    }
                    return sendWithProvisional(request, dest.address(), autoPrepareHeaders, timeout);
                });
    }

    public Flux<SipResponse> sendWithProvisional(SipRequest request,
                                                 InetSocketAddress destination,
                                                 boolean autoPrepareHeaders,
                                                 Duration timeout) {
        SipTransport transport = requestFactory.resolveTransport(request);
        if (transport.isReliable()) {
            return streamTransaction.sendWithProvisional(request, destination, transport, autoPrepareHeaders, timeout);
        }
        return udpTransaction.sendWithProvisional(request, destination, autoPrepareHeaders, timeout);
    }

    public void sendOneWay(SipRequest request, InetSocketAddress destination) {
        SipTransport transport = requestFactory.resolveTransport(request);
        SipTransportStrategy strategy = transportRegistry.get(transport);
        if (strategy.isReliable()) {
            strategy.sendClientStreamMessage(getClientContext(), request, destination);
        } else {
            server.sendUdp(request, destination);
        }
    }

    public Mono<SipResponse> send(SipRequest request, InetSocketAddress destination, SipTransport transport) {
        request.setTransport(transport);
        return send(request, destination);
    }

    public Flux<SipResponse> sendWithProvisional(SipRequest request, InetSocketAddress destination, SipTransport transport) {
        request.setTransport(transport);
        return sendWithProvisional(request, destination);
    }

    // ==========================================
    // Dialog & Mid-Dialog Convenience Methods
    // ==========================================

    public Mono<Void> sendAck(SipRequest originalInvite, SipResponse okResponse, InetSocketAddress destination) {
        return sendAck(originalInvite, okResponse, destination, null, null, requestFactory.resolveTransport(originalInvite));
    }

    public Mono<Void> sendAck(SipRequest originalInvite, SipResponse okResponse, InetSocketAddress destination, String body, String contentType) {
        return sendAck(originalInvite, okResponse, destination, body, contentType, requestFactory.resolveTransport(originalInvite));
    }

    public Mono<Void> sendAck(SipRequest originalInvite, SipResponse okResponse, InetSocketAddress destination, SipTransport transport) {
        return sendAck(originalInvite, okResponse, destination, null, null, transport);
    }

    public Mono<Void> sendAck(SipRequest originalInvite, SipResponse okResponse, InetSocketAddress destination,
                              String body, String contentType, SipTransport transport) {
        SipTransport tx = (transport != null) ? transport : requestFactory.resolveTransport(originalInvite);
        SipTransportStrategy strategy = transportRegistry.get(tx);
        SipRequest ack = requestFactory.buildAck(originalInvite, okResponse, tx, body, contentType);

        if (strategy.isReliable()) {
            return Mono.create(sink -> strategy.sendClientStreamMessage(getClientContext(), ack, destination)
                    .addListener((ChannelFutureListener) future -> {
                        if (future.isSuccess()) sink.success();
                        else sink.error(future.cause());
                    }));
        }
        return Mono.fromRunnable(() -> server.sendUdp(ack, destination));
    }

    public Mono<Void> sendAckTls(SipRequest originalInvite, SipResponse okResponse, InetSocketAddress destination) {
        return sendAck(originalInvite, okResponse, destination, null, null, SipTransport.TLS);
    }

    public Mono<Void> sendAckTls(SipRequest originalInvite, SipResponse okResponse, InetSocketAddress destination, String body, String contentType) {
        return sendAck(originalInvite, okResponse, destination, body, contentType, SipTransport.TLS);
    }

    public Mono<Void> sendAckTcp(SipRequest originalInvite, SipResponse okResponse, InetSocketAddress destination) {
        return sendAck(originalInvite, okResponse, destination, null, null, SipTransport.TCP);
    }

    public Mono<Void> sendAckTcp(SipRequest originalInvite, SipResponse okResponse, InetSocketAddress destination, String body, String contentType) {
        return sendAck(originalInvite, okResponse, destination, body, contentType, SipTransport.TCP);
    }

    public Mono<SipResponse> sendPrack(SipRequest originalInvite, SipResponse reliableProvisionalResponse, InetSocketAddress destination) {
        return sendPrack(originalInvite, reliableProvisionalResponse, destination, requestFactory.resolveTransport(originalInvite));
    }

    public Mono<SipResponse> sendPrack(SipRequest originalInvite, SipResponse reliableProvisionalResponse, InetSocketAddress destination, SipTransport transport) {
        return sendPrack(originalInvite, reliableProvisionalResponse, destination, null, null, transport);
    }

    public Mono<SipResponse> sendPrack(SipRequest originalInvite, SipResponse reliableProvisionalResponse, InetSocketAddress destination,
                                       String body, String contentType, SipTransport transport) {
        SipRequest prack = buildPrack(originalInvite, reliableProvisionalResponse, transport, body, contentType);
        return send(prack, destination, transport);
    }

    public SipRequest buildPrack(SipRequest originalInvite, SipResponse reliableProvisionalResponse, SipTransport transport, String body, String contentType) {
        return requestFactory.buildPrack(originalInvite, reliableProvisionalResponse, transport, body, contentType);
    }

    public Mono<SipResponse> sendBye(SipRequest originalInvite, SipResponse okResponse, InetSocketAddress destination) {
        return sendBye(originalInvite, okResponse, destination, requestFactory.resolveTransport(originalInvite));
    }

    public Mono<SipResponse> sendBye(SipRequest originalInvite, SipResponse okResponse, InetSocketAddress destination, SipTransport transport) {
        return send(requestFactory.buildBye(originalInvite, okResponse), destination, transport);
    }

    public Mono<SipResponse> sendCancel(SipRequest originalInvite, InetSocketAddress destination) {
        return sendCancel(originalInvite, destination, requestFactory.resolveTransport(originalInvite));
    }

    public Mono<SipResponse> sendCancel(SipRequest originalInvite, InetSocketAddress destination, SipTransport transport) {
        return send(requestFactory.buildCancel(originalInvite, transport), destination, transport);
    }

    public Mono<SipResponse> sendDtmf(SipRequest originalInvite, SipResponse okResponse, DtmfSignal signal, InetSocketAddress destination) {
        return sendDtmf(originalInvite, okResponse, signal, destination, requestFactory.resolveTransport(originalInvite));
    }

    public Mono<SipResponse> sendDtmf(SipRequest originalInvite, SipResponse okResponse, DtmfSignal signal, InetSocketAddress destination, SipTransport transport) {
        return send(requestFactory.buildDtmfInfo(originalInvite, okResponse, signal, transport), destination, transport);
    }

    public Mono<SipResponse> sendDtmfMessage(String targetUri, DtmfSignal signal, InetSocketAddress destination) {
        return sendDtmfMessage(targetUri, signal, destination, SipTransport.UDP);
    }

    public Mono<SipResponse> sendDtmfMessage(String targetUri, DtmfSignal signal, InetSocketAddress destination, SipTransport transport) {
        return send(requestFactory.buildDtmfMessage(targetUri, signal, transport), destination);
    }

    public Mono<SipResponse> sendInfo(SipRequest request, InetSocketAddress destination) {
        return send(request, destination);
    }

    public Mono<SipResponse> sendRegister(String registrarDomain,
                                          String user,
                                          String contactUri,
                                          int expiresSeconds,
                                          String callId,
                                          long cseq,
                                          String fromTag,
                                          SipTransport transport,
                                          InetSocketAddress registrarAddress) {
        SipRequest register = requestFactory.buildRegister(
                registrarDomain, user, contactUri, expiresSeconds, callId, cseq, fromTag, transport);
        return send(register, registrarAddress, transport);
    }
}
