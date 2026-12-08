package net.pilgrim.sip.transport.strategy;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.*;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import net.pilgrim.sip.config.SipServerConfiguration;
import net.pilgrim.sip.model.SipMessage;
import net.pilgrim.sip.transport.SipStreamEncoder;
import net.pilgrim.sip.transport.SipStreamFrameDecoder;
import net.pilgrim.sip.transport.SipTcpServerHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;

/**
 * Base strategy for stream-oriented SIP transports (TCP, TLS).
 */
public abstract class AbstractStreamTransportStrategy implements SipTransportStrategy {

    private static final Logger LOG = LoggerFactory.getLogger(AbstractStreamTransportStrategy.class);

    protected EventLoopGroup bossGroup;
    protected EventLoopGroup workerGroup;
    protected Channel serverChannel;
    protected InetSocketAddress boundAddress;
    protected volatile boolean running = false;

    /**
     * Hook to configure transport-specific channel handlers (e.g. SSL) before standard framing.
     */
    protected abstract void configureServerChannel(SocketChannel ch, ServerTransportContext context);

    /**
     * Resolves the configured host for this transport.
     */
    protected abstract String getConfiguredHost(SipServerConfiguration config);

    /**
     * Resolves the configured port for this transport.
     */
    protected abstract int getConfiguredPort(SipServerConfiguration config);

    /**
     * Resolves worker thread count.
     */
    protected int getWorkerThreads(SipServerConfiguration config) {
        return 2;
    }

    protected final java.util.concurrent.ConcurrentMap<InetSocketAddress, Channel> connectedChannels = new java.util.concurrent.ConcurrentHashMap<>();

    @Override
    public synchronized void startServer(ServerTransportContext context) throws InterruptedException {
        if (running) {
            return;
        }

        SipServerConfiguration config = context.configuration();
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
                        p.addLast("streamDecoder", new SipStreamFrameDecoder(context.parser(), getTransport()));
                        p.addLast("streamEncoder", new SipStreamEncoder(context.encoder()));
                        p.addLast("channelTracker", new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelActive(ChannelHandlerContext ctx) throws Exception {
                                InetSocketAddress remote = (InetSocketAddress) ctx.channel().remoteAddress();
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
        for (Channel ch : connectedChannels.values()) {
            try {
                ch.close().syncUninterruptibly();
            } catch (Exception ignored) {}
        }
        connectedChannels.clear();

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

        // 1. Check for active established inbound channel to this exact remote address
        Channel activeChannel = connectedChannels.get(destination);
        if (activeChannel != null && activeChannel.isActive()) {
            LOG.info("Reusing active SIP {} connection to {}", getTransport(), destination);
            return activeChannel.writeAndFlush(message);
        }

        // 2. Check for active channel whose remote host and port match destination
        if (destination.getAddress() != null) {
            for (java.util.Map.Entry<InetSocketAddress, Channel> entry : connectedChannels.entrySet()) {
                if (entry.getKey().getAddress().equals(destination.getAddress())
                        && entry.getKey().getPort() == destination.getPort()
                        && entry.getValue().isActive()) {
                    LOG.info("Reusing port-matched active SIP {} connection from {} for destination {}",
                            getTransport(), entry.getKey(), destination);
                    return entry.getValue().writeAndFlush(message);
                }
            }
            // 2b. Fallback to any active channel on same host if destination is ephemeral or wildcard
            for (java.util.Map.Entry<InetSocketAddress, Channel> entry : connectedChannels.entrySet()) {
                if (entry.getKey().getAddress().equals(destination.getAddress()) && entry.getValue().isActive()) {
                    LOG.info("Reusing host-matched active SIP {} connection from {} for destination {}",
                            getTransport(), entry.getKey(), destination);
                    return entry.getValue().writeAndFlush(message);
                }
            }
        }

        // 3. Fallback to outbound connection if no active channel exists
        Bootstrap bootstrap = new Bootstrap();
        bootstrap.group(workerGroup)
                .channel(NioSocketChannel.class)
                .option(ChannelOption.TCP_NODELAY, true)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        configureOutboundChannel(ch, destination);
                        ch.pipeline().addLast("streamEncoder", new SipStreamEncoder(message instanceof SipMessage ? new net.pilgrim.sip.parser.SipEncoder() : null));
                    }
                });

        ChannelFuture connectFuture = bootstrap.connect(destination);
        ChannelPromise writePromise = connectFuture.channel().newPromise();
        connectFuture.addListener((ChannelFutureListener) future -> {
            if (!future.isSuccess()) {
                LOG.error("Failed opening outbound SIP {} connection to {}: {}",
                        getTransport(), destination, future.cause().getMessage(), future.cause());
                writePromise.setFailure(future.cause());
                return;
            }
            Channel channel = future.channel();
            channel.writeAndFlush(message).addListener((ChannelFutureListener) writeFuture -> {
                try {
                    if (writeFuture.isSuccess()) {
                        writePromise.setSuccess();
                    } else {
                        writePromise.setFailure(writeFuture.cause());
                    }
                } finally {
                    channel.close();
                }
            });
        });

        return writePromise;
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

        Bootstrap bootstrap = new Bootstrap();
        bootstrap.group(context.clientWorkerGroup())
                .channel(NioSocketChannel.class)
                .option(ChannelOption.TCP_NODELAY, true)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        configureOutboundClientChannel(ch, context, destination);
                        ch.pipeline().addLast("streamEncoder", new SipStreamEncoder(context.encoder()));
                    }
                });

        ChannelFuture connectFuture = bootstrap.connect(destination);
        ChannelPromise writePromise = connectFuture.channel().newPromise();
        connectFuture.addListener((ChannelFutureListener) future -> {
            if (!future.isSuccess()) {
                LOG.error("Failed opening client SIP {} connection to {}: {}",
                        getTransport(), destination, future.cause().getMessage(), future.cause());
                writePromise.setFailure(future.cause());
                return;
            }
            Channel channel = future.channel();
            channel.writeAndFlush(message).addListener((ChannelFutureListener) writeFuture -> {
                try {
                    if (writeFuture.isSuccess()) {
                        writePromise.setSuccess();
                    } else {
                        writePromise.setFailure(writeFuture.cause());
                    }
                } finally {
                    channel.close();
                }
            });
        });

        return writePromise;
    }

    protected void configureOutboundClientChannel(SocketChannel ch, ClientTransportContext context, InetSocketAddress destination) {
        // Default no-op for plain TCP, overridden in TLS
    }
}
