package net.pilgrim.sip.client;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.*;
import io.netty.channel.socket.nio.NioSocketChannel;
import net.pilgrim.sip.config.SipServerConfiguration;
import net.pilgrim.sip.model.SipMessage;
import net.pilgrim.sip.model.SipMethod;
import net.pilgrim.sip.model.SipRequest;
import net.pilgrim.sip.model.SipResponse;
import net.pilgrim.sip.model.SipTransport;
import net.pilgrim.sip.transport.strategy.ClientTransportContext;
import net.pilgrim.sip.transport.strategy.SipTransportRegistry;
import net.pilgrim.sip.transport.strategy.SipTransportStrategy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Executes reliable stream-oriented (TCP / TLS) SIP client transactions over Netty channels
 * with RFC 3261 Timer B/F and ring timeout enforcement.
 */
final class SipStreamClientTransaction {

    private static final Logger LOG = LoggerFactory.getLogger(SipStreamClientTransaction.class);

    private final EventLoopGroup clientTcpGroup;
    private final SipServerConfiguration configuration;
    private final SipTransportRegistry transportRegistry;
    private final SipClientRequestFactory requestFactory;
    private final Supplier<ClientTransportContext> contextSupplier;

    SipStreamClientTransaction(EventLoopGroup clientTcpGroup,
                               SipServerConfiguration configuration,
                               SipTransportRegistry transportRegistry,
                               SipClientRequestFactory requestFactory,
                               Supplier<ClientTransportContext> contextSupplier) {
        this.clientTcpGroup = clientTcpGroup;
        this.configuration = configuration;
        this.transportRegistry = transportRegistry;
        this.requestFactory = requestFactory;
        this.contextSupplier = contextSupplier;
    }

    Flux<SipResponse> sendWithProvisional(SipRequest request,
                                          InetSocketAddress destination,
                                          SipTransport transport,
                                          boolean autoPrepareHeaders,
                                          Duration timeout) {
        boolean isInvite = request.getMethod() == SipMethod.INVITE;
        long initialTimeoutMs = (timeout != null)
                ? timeout.toMillis()
                : (isInvite ? configuration.getTimerBDelayMs() : configuration.getTimerFDelayMs());

        SipTransportStrategy strategy = transportRegistry.get(transport);

        return Flux.create(sink -> {
            AtomicReference<Disposable> timeoutTimer = new AtomicReference<>();
            AtomicReference<Channel> channelRef = new AtomicReference<>();
            AtomicReference<ChannelFuture> connectFutureRef = new AtomicReference<>();

            sink.onDispose(() -> {
                Disposable t = timeoutTimer.getAndSet(null);
                if (t != null) t.dispose();
                ChannelFuture cf = connectFutureRef.get();
                if (cf != null && !cf.isDone()) cf.cancel(false);
                Channel ch = channelRef.get();
                if (ch != null && ch.isOpen()) ch.close();
            });

            try {
                if (autoPrepareHeaders) {
                    requestFactory.prepareHeaders(request, transport);
                } else {
                    requestFactory.ensureVia(request, transport, strategy.getPort(configuration));
                }

                AtomicBoolean finalResponseReceived = new AtomicBoolean(false);
                AtomicBoolean ringTimeoutStarted = new AtomicBoolean(false);

                Consumer<String> scheduleTimeout = timerName -> {
                    long delayMs = "Ring timeout".equals(timerName) ? configuration.getRingTimeoutMs() : initialTimeoutMs;
                    Disposable d = Mono.delay(Duration.ofMillis(delayMs), Schedulers.parallel())
                            .subscribe(tick -> {
                                if (!sink.isCancelled() && !finalResponseReceived.get()) {
                                    Channel ch = channelRef.get();
                                    if (ch != null && ch.isOpen()) ch.close();
                                    sink.error(new TimeoutException(timerName + " expired after " + delayMs + "ms without response"));
                                }
                            });
                    Disposable old = timeoutTimer.getAndSet(d);
                    if (old != null) old.dispose();
                };

                scheduleTimeout.accept(isInvite ? "Timer B" : "Timer F");

                ChannelInboundHandler clientHandler = new SimpleChannelInboundHandler<SipMessage>() {
                    @Override
                    protected void channelRead0(ChannelHandlerContext ctx, SipMessage msg) {
                        if (msg instanceof SipResponse resp) {
                            if (resp.isProvisional()) {
                                if (isInvite) {
                                    Disposable currentTimeout = timeoutTimer.getAndSet(null);
                                    if (currentTimeout != null) currentTimeout.dispose();
                                    if (configuration.getRingTimeoutMs() > 0 && ringTimeoutStarted.compareAndSet(false, true)) {
                                        scheduleTimeout.accept("Ring timeout");
                                    }
                                }
                                sink.next(resp);
                            } else if (resp.isFinal()) {
                                finalResponseReceived.set(true);
                                Disposable currentTimeout = timeoutTimer.getAndSet(null);
                                if (currentTimeout != null) currentTimeout.dispose();
                                if (isInvite && resp.getStatusCode() >= 300) {
                                    // RFC 3261 §17.1.1.3: Send 3xx-6xx ACK with matching INVITE Via branch before closing
                                    channelRef.set(null);
                                    SipRequest ack = requestFactory.buildAck(request, resp, transport);
                                    ctx.writeAndFlush(ack).addListener(ChannelFutureListener.CLOSE);
                                    sink.next(resp);
                                    sink.complete();
                                } else {
                                    sink.next(resp);
                                    sink.complete();
                                    ctx.close();
                                }
                            }
                        }
                    }

                    @Override
                    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                        Disposable currentTimeout = timeoutTimer.getAndSet(null);
                        if (currentTimeout != null) currentTimeout.dispose();
                        LOG.error("Client {} error from {}: {}", transport, destination, cause.getMessage());
                        sink.error(cause);
                        ctx.close();
                    }
                };

                Bootstrap bootstrap = new Bootstrap();
                bootstrap.group(clientTcpGroup)
                        .channel(NioSocketChannel.class)
                        .option(ChannelOption.TCP_NODELAY, true)
                        .handler(strategy.createClientChannelInitializer(contextSupplier.get(), destination, clientHandler));

                ChannelFuture connectFuture = bootstrap.connect(destination);
                connectFutureRef.set(connectFuture);
                connectFuture.addListener((ChannelFutureListener) future -> {
                    if (future.isSuccess()) {
                        Channel ch = future.channel();
                        channelRef.set(ch);
                        if (sink.isCancelled()) {
                            ch.close();
                            return;
                        }
                        ch.writeAndFlush(request);
                    } else {
                        Disposable t = timeoutTimer.getAndSet(null);
                        if (t != null) t.dispose();
                        if (!sink.isCancelled()) {
                            sink.error(future.cause());
                        }
                    }
                });
            } catch (Exception e) {
                Disposable t = timeoutTimer.getAndSet(null);
                if (t != null) t.dispose();
                sink.error(e);
            }
        });
    }
}
