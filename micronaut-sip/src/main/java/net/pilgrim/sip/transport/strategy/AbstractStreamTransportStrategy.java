package net.pilgrim.sip.transport.strategy;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.*;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import net.pilgrim.sip.config.SipServerConfiguration;
import net.pilgrim.sip.model.SipMessage;
import net.pilgrim.sip.parser.SipEncoder;
import net.pilgrim.sip.transport.SipStreamEncoder;
import net.pilgrim.sip.transport.SipStreamFrameDecoder;
import net.pilgrim.sip.transport.SipTcpServerHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Base strategy for stream-oriented SIP transports (TCP, TLS).
 * Enforces connection limits, idle timeouts, exact (host, port) connection matching, and RFC 5923 outbound reuse.
 */
public abstract class AbstractStreamTransportStrategy implements SipTransportStrategy {

    private static final Logger LOG = LoggerFactory.getLogger(AbstractStreamTransportStrategy.class);
    private static final int DEFAULT_IDLE_TIMEOUT_SECONDS = 120;

    protected EventLoopGroup bossGroup;
    protected EventLoopGroup workerGroup;
    protected Channel serverChannel;
    protected InetSocketAddress boundAddress;
    protected volatile boolean running = false;
    protected volatile int streamIdleTimeoutSeconds = DEFAULT_IDLE_TIMEOUT_SECONDS;
    protected volatile SipEncoder serverEncoder = new SipEncoder();

    protected final ConcurrentMap<InetSocketAddress, Channel> connectedChannels = new ConcurrentHashMap<>();
    protected final ConcurrentMap<InetSocketAddress, Channel> outboundChannels = new ConcurrentHashMap<>();
    protected final ConcurrentMap<InetSocketAddress, Channel> clientOutboundChannels = new ConcurrentHashMap<>();

    /**
     * Hook to configure transport-specific channel handlers (e.g. SSL) before standard framing.
     */
    protected abstract void configureServerChannel(SocketChannel ch, ServerTransportContext context);

    protected abstract String getConfiguredHost(SipServerConfiguration config);

    protected abstract int getConfiguredPort(SipServerConfiguration config);

    protected int getWorkerThreads(SipServerConfiguration config) {
        return 2;
    }

    @Override
    public synchronized void startServer(ServerTransportContext context) throws InterruptedException {
        if (running) {
            return;
        }

        SipServerConfiguration config = context.configuration();
        this.streamIdleTimeoutSeconds = config.getStreamIdleTimeoutSeconds();
        this.serverEncoder = context.encoder() != null ? context.encoder() : new SipEncoder();
        int maxConnections = config.getMaxStreamConnections();
        bossGroup = new NioEventLoopGroup(1);
        workerGroup = new NioEventLoopGroup(getWorkerThreads(config));

        ServerBootstrap bootstrap = new ServerBootstrap();
        bootstrap.group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .option(ChannelOption.SO_REUSEADDR, true)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childOption(ChannelOption.SO_KEEPALIVE, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        configureServerChannel(ch, context);
                        ChannelPipeline p = ch.pipeline();
                        addIdleTimeoutHandlers(p, streamIdleTimeoutSeconds);
                        p.addLast("streamDecoder", new SipStreamFrameDecoder(context.parser(), getTransport()));
                        p.addLast("streamEncoder", new SipStreamEncoder(serverEncoder));
                        p.addLast("channelTracker", new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelActive(ChannelHandlerContext ctx) throws Exception {
                                InetSocketAddress remote = (InetSocketAddress) ctx.channel().remoteAddress();
                                if (maxConnections > 0 && connectedChannels.size() >= maxConnections) {
                                    LOG.warn("Rejecting SIP {} connection from {}: maxStreamConnections ({}) reached",
                                            getTransport(), remote, maxConnections);
                                    ctx.close();
                                    return;
                                }
                                if (remote != null) {
                                    connectedChannels.put(remote, ctx.channel());
                                    LOG.debug("Tracking active SIP {} channel from {}", getTransport(), remote);
                                }
                                super.channelActive(ctx);
                            }

                            @Override
                            public void channelInactive(ChannelHandlerContext ctx) throws Exception {
                                InetSocketAddress remote = (InetSocketAddress) ctx.channel().remoteAddress();
                                if (remote != null) {
                                    connectedChannels.remove(remote, ctx.channel());
                                    LOG.debug("Untracked active SIP {} channel from {}", getTransport(), remote);
                                }
                                super.channelInactive(ctx);
                            }
                        });
                        p.addLast(getTransport().name().toLowerCase() + "Handler",
                                new SipTcpServerHandler(context.dispatcher(), context.responseRouter()));
                    }
                });

        int port = getConfiguredPort(config);
        String host = getConfiguredHost(config);
        InetSocketAddress bindTarget = "0.0.0.0".equals(host)
                ? new InetSocketAddress(port)
                : new InetSocketAddress(host, port);

        ChannelFuture future = bootstrap.bind(bindTarget).sync();
        serverChannel = future.channel();
        boundAddress = (InetSocketAddress) serverChannel.localAddress();
        running = true;
        context.metrics().setTransportActive(getTransport().name().toLowerCase(), true);
        LOG.info("SIP {} Server listening on {}", getTransport(), boundAddress);
    }

    @Override
    public synchronized void stopServer() {
        if (!running && bossGroup == null && workerGroup == null && serverChannel == null) {
            return;
        }
        running = false;
        closeAll(connectedChannels);
        closeAll(outboundChannels);
        closeAll(clientOutboundChannels);

        if (serverChannel != null) {
            try {
                serverChannel.close().syncUninterruptibly();
            } catch (Exception ignored) {}
            serverChannel = null;
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully();
            bossGroup = null;
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully();
            workerGroup = null;
        }
        boundAddress = null;
        LOG.info("SIP {} Server stopped.", getTransport());
    }

    private static void closeAll(ConcurrentMap<InetSocketAddress, Channel> map) {
        for (Channel ch : map.values()) {
            try {
                ch.close().syncUninterruptibly();
            } catch (Exception ignored) {}
        }
        map.clear();
    }

    @Override
    public boolean isRunning() {
        return running && serverChannel != null && serverChannel.isActive();
    }

    @Override
    public InetSocketAddress getBoundAddress() {
        return boundAddress;
    }

    @Override
    public int getPort(SipServerConfiguration configuration) {
        return boundAddress != null ? boundAddress.getPort() : getConfiguredPort(configuration);
    }

    @Override
    public ChannelFuture sendServerMessage(SipMessage message, InetSocketAddress destination) {
        if (!running || workerGroup == null) {
            throw new IllegalStateException("SIP " + getTransport() + " server is not running");
        }
        if (destination == null) {
            throw new IllegalArgumentException("SIP " + getTransport() + " destination must not be null");
        }

        message.setTransport(getTransport());
        message.setRemoteAddress(destination);

        // 1. Exact (host, port) match on active inbound channel (never match host-only to prevent cross-client hijacking)
        Channel inbound = findExactChannel(connectedChannels, destination);
        if (inbound != null) {
            LOG.debug("Reusing exact active inbound SIP {} connection to {}", getTransport(), destination);
            return inbound.writeAndFlush(message);
        }

        // 2. RFC 5923: Reuse existing pooled outbound channel to exact destination
        Channel pooled = findExactChannel(outboundChannels, destination);
        if (pooled != null) {
            LOG.debug("Reusing pooled outbound SIP {} connection to {}", getTransport(), destination);
            return pooled.writeAndFlush(message);
        }

        // 3. Open new persistent outbound connection (closed on idle timeout or peer FIN)
        return openAndWritePooled(workerGroup, outboundChannels, destination, message, streamIdleTimeoutSeconds,
                ch -> {
                    configureOutboundChannel(ch, destination);
                    ch.pipeline().addLast("streamEncoder", new SipStreamEncoder(serverEncoder));
                });
    }

    protected void configureOutboundChannel(SocketChannel ch, InetSocketAddress destination) {
        // Default no-op for plain TCP, overridden in TLS for SSL
    }

    @Override
    public ChannelFuture sendClientStreamMessage(ClientTransportContext context, SipMessage message, InetSocketAddress destination) {
        if (destination == null) {
            throw new IllegalArgumentException("SIP " + getTransport() + " destination must not be null");
        }

        message.setTransport(getTransport());
        message.setRemoteAddress(destination);

        Channel pooled = findExactChannel(clientOutboundChannels, destination);
        if (pooled != null) {
            LOG.debug("Reusing pooled client SIP {} connection to {}", getTransport(), destination);
            return pooled.writeAndFlush(message);
        }

        int idleSec = context.configuration() != null
                ? context.configuration().getStreamIdleTimeoutSeconds()
                : DEFAULT_IDLE_TIMEOUT_SECONDS;

        return openAndWritePooled(context.clientWorkerGroup(), clientOutboundChannels, destination, message, idleSec,
                ch -> {
                    configureOutboundClientChannel(ch, context, destination);
                    ch.pipeline().addLast("streamEncoder", new SipStreamEncoder(context.encoder()));
                });
    }

    private ChannelFuture openAndWritePooled(EventLoopGroup group,
                                             ConcurrentMap<InetSocketAddress, Channel> pool,
                                             InetSocketAddress destination,
                                             SipMessage message,
                                             int idleSec,
                                             java.util.function.Consumer<SocketChannel> channelConfigurer) {
        Bootstrap bootstrap = new Bootstrap();
        bootstrap.group(group)
                .channel(NioSocketChannel.class)
                .option(ChannelOption.TCP_NODELAY, true)
                .option(ChannelOption.SO_KEEPALIVE, true)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        channelConfigurer.accept(ch);
                        addIdleTimeoutHandlers(ch.pipeline(), idleSec);
                        ch.pipeline().addLast("poolCleanup", new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelInactive(ChannelHandlerContext ctx) throws Exception {
                                pool.remove(destination, ctx.channel());
                                super.channelInactive(ctx);
                            }
                        });
                    }
                });

        ChannelFuture connectFuture = bootstrap.connect(destination);
        ChannelPromise writePromise = connectFuture.channel().newPromise();
        connectFuture.addListener((ChannelFutureListener) future -> {
            if (!future.isSuccess()) {
                LOG.error("Failed opening SIP {} connection to {}: {}",
                        getTransport(), destination, future.cause().getMessage(), future.cause());
                writePromise.setFailure(future.cause());
                return;
            }
            Channel channel = future.channel();
            Channel previous = pool.put(destination, channel);
            if (previous != null && previous != channel && previous.isOpen()) {
                previous.close();
            }
            channel.writeAndFlush(message).addListener((ChannelFutureListener) writeFuture -> {
                if (writeFuture.isSuccess()) {
                    writePromise.setSuccess();
                } else {
                    pool.remove(destination, channel);
                    channel.close();
                    writePromise.setFailure(writeFuture.cause());
                }
            });
        });

        return writePromise;
    }

    private static Channel findExactChannel(ConcurrentMap<InetSocketAddress, Channel> map, InetSocketAddress destination) {
        Channel exact = map.get(destination);
        if (exact != null && exact.isActive()) {
            return exact;
        }
        if (destination.getAddress() != null) {
            for (var entry : map.entrySet()) {
                InetSocketAddress key = entry.getKey();
                if (key.getAddress() != null
                        && key.getAddress().equals(destination.getAddress())
                        && key.getPort() == destination.getPort()
                        && entry.getValue().isActive()) {
                    return entry.getValue();
                }
            }
        }
        return null;
    }

    private void addIdleTimeoutHandlers(ChannelPipeline pipeline, int idleTimeoutSeconds) {
        if (idleTimeoutSeconds <= 0) {
            return;
        }
        pipeline.addLast("idleStateHandler", new IdleStateHandler(0, 0, idleTimeoutSeconds));
        pipeline.addLast("idleCloseHandler", new ChannelInboundHandlerAdapter() {
            @Override
            public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
                if (evt instanceof IdleStateEvent) {
                    LOG.debug("Closing idle SIP {} channel from {} after {}s",
                            getTransport(), ctx.channel().remoteAddress(), idleTimeoutSeconds);
                    ctx.close();
                    return;
                }
                super.userEventTriggered(ctx, evt);
            }
        });
    }

    protected void configureOutboundClientChannel(SocketChannel ch, ClientTransportContext context, InetSocketAddress destination) {
        // Default no-op for plain TCP, overridden in TLS
    }
}
