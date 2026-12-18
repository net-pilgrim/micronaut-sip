package net.pilgrim.sigtransim;

import com.sun.nio.sctp.*;
import net.pilgrim.sgw.m3ua.M3uaCodec;
import net.pilgrim.sgw.m3ua.M3uaMessage;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Unified M3UA frame transport over native Linux SCTP (PPID=3) and TCP.
 */
public final class SigtranTransport {

    public static final int MAX_MESSAGE_SIZE = 65_536;
    public static final int M3UA_PPID = 3;
    private static final long SEND_TIMEOUT_MS = 5_000L;

    private SigtranTransport() {}

    public interface Connection extends Closeable {
        void send(M3uaMessage message) throws IOException;

        /**
         * Receives the next M3UA message within {@code timeoutMs}, or returns {@code null} on clean peer EOF.
         *
         * @throws SocketTimeoutException if no frame arrives before {@code timeoutMs}
         */
        M3uaMessage receive(long timeoutMs) throws IOException;

        SigtranScenario.Transport transport();

        String remoteAddress();
    }

    public interface Server extends Closeable {
        Connection accept() throws IOException;

        int localPort();

        SigtranScenario.Transport transport();
    }

    public static boolean isNativeSctpSupported() {
        try (SctpChannel ch = SctpChannel.open()) {
            return ch != null;
        } catch (Throwable t) {
            return false;
        }
    }

    public static Connection connect(SigtranScenario.Transport transport, String host, int port, int connectTimeoutMs) throws IOException {
        InetSocketAddress addr = new InetSocketAddress(host, port);
        if (transport == SigtranScenario.Transport.SCTP) {
            SctpChannel ch = SctpChannel.open();
            try {
                ch.configureBlocking(false);
                if (!ch.connect(addr)) {
                    try (Selector sel = Selector.open()) {
                        ch.register(sel, SelectionKey.OP_CONNECT);
                        int timeout = Math.max(1, connectTimeoutMs);
                        if (sel.select(timeout) == 0 || !ch.finishConnect()) {
                            throw new SocketTimeoutException("SCTP connect timed out after " + timeout + " ms to " + addr);
                        }
                    }
                }
                return new SctpConnection(ch);
            } catch (IOException | RuntimeException e) {
                try { ch.close(); } catch (Exception ignored) {}
                throw e;
            }
        }
        Socket socket = new Socket();
        try {
            socket.connect(addr, Math.max(1, connectTimeoutMs));
            socket.setTcpNoDelay(true);
            return new TcpConnection(socket);
        } catch (IOException | RuntimeException e) {
            try { socket.close(); } catch (Exception ignored) {}
            throw e;
        }
    }

    public static Server bind(SigtranScenario.Transport transport, String host, int port) throws IOException {
        InetSocketAddress addr = new InetSocketAddress(host, port);
        if (transport == SigtranScenario.Transport.SCTP) {
            SctpServerChannel srv = SctpServerChannel.open();
            try {
                srv.bind(addr);
                return new SctpServer(srv);
            } catch (IOException | RuntimeException e) {
                try { srv.close(); } catch (Exception ignored) {}
                throw e;
            }
        }
        ServerSocket srv = new ServerSocket();
        try {
            srv.setReuseAddress(true);
            srv.bind(addr);
            return new TcpServer(srv);
        } catch (IOException | RuntimeException e) {
            try { srv.close(); } catch (Exception ignored) {}
            throw e;
        }
    }

    private static final class SctpServer implements Server {
        private final SctpServerChannel channel;
        private final Selector acceptSelector;
        private final int port;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        SctpServer(SctpServerChannel channel) throws IOException {
            this.channel = channel;
            InetSocketAddress local = (InetSocketAddress) channel.getAllLocalAddresses().iterator().next();
            this.port = local.getPort();
            // Non-blocking + Selector ensures close() wakes accept() immediately on Linux JDK SctpServerChannel
            this.channel.configureBlocking(false);
            this.acceptSelector = Selector.open();
            this.channel.register(this.acceptSelector, SelectionKey.OP_ACCEPT);
        }

        @Override
        public Connection accept() throws IOException {
            while (!closed.get() && channel.isOpen()) {
                try {
                    acceptSelector.selectedKeys().clear();
                    acceptSelector.select();
                } catch (java.nio.channels.ClosedSelectorException e) {
                    throw new java.nio.channels.ClosedChannelException();
                }
                if (closed.get() || !channel.isOpen()) {
                    throw new java.nio.channels.ClosedChannelException();
                }
                SctpChannel client = channel.accept();
                if (client != null) {
                    return new SctpConnection(client);
                }
            }
            throw new java.nio.channels.ClosedChannelException();
        }

        @Override
        public int localPort() { return port; }

        @Override
        public SigtranScenario.Transport transport() { return SigtranScenario.Transport.SCTP; }

        @Override
        public void close() throws IOException {
            closed.set(true);
            acceptSelector.wakeup();
            try { acceptSelector.close(); } catch (Exception ignored) {}
            channel.close();
        }
    }

    private static final class SctpConnection implements Connection {
        private final SctpChannel channel;
        private final Selector readSelector;
        private final Selector writeSelector;
        private final String remote;
        private final ByteBuffer recvBuf = ByteBuffer.allocate(MAX_MESSAGE_SIZE);
        private final AtomicBoolean peerShutdown = new AtomicBoolean(false);
        private final AbstractNotificationHandler<AtomicBoolean> notificationHandler = new AbstractNotificationHandler<>() {
            @Override
            public HandlerResult handleNotification(ShutdownNotification notification, AtomicBoolean shutdown) {
                shutdown.set(true);
                return HandlerResult.RETURN;
            }

            @Override
            public HandlerResult handleNotification(AssociationChangeNotification notification, AtomicBoolean shutdown) {
                var ev = notification.event();
                if (ev == AssociationChangeNotification.AssocChangeEvent.SHUTDOWN
                        || ev == AssociationChangeNotification.AssocChangeEvent.COMM_LOST) {
                    shutdown.set(true);
                    return HandlerResult.RETURN;
                }
                return HandlerResult.CONTINUE;
            }
        };

        SctpConnection(SctpChannel channel) throws IOException {
            this.channel = channel;
            this.remote = String.valueOf(channel.getRemoteAddresses());
            this.channel.configureBlocking(false);
            this.readSelector = Selector.open();
            this.writeSelector = Selector.open();
            try {
                this.channel.register(this.readSelector, SelectionKey.OP_READ);
                this.channel.register(this.writeSelector, SelectionKey.OP_WRITE);
            } catch (IOException | RuntimeException e) {
                try { readSelector.close(); } catch (Exception ignored) {}
                try { writeSelector.close(); } catch (Exception ignored) {}
                throw e;
            }
        }

        @Override
        public synchronized void send(M3uaMessage message) throws IOException {
            byte[] encoded = M3uaCodec.encode(message);
            MessageInfo info = MessageInfo.createOutgoing(null, 0);
            info.payloadProtocolID(M3UA_PPID);
            ByteBuffer buf = ByteBuffer.wrap(encoded);
            long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SEND_TIMEOUT_MS);

            while (buf.hasRemaining()) {
                int sent = channel.send(buf, info);
                if (sent > 0) {
                    return; // SCTP send is atomic per message
                }
                long remMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
                if (remMs <= 0) {
                    throw new SocketTimeoutException("Timed out writing SCTP M3UA frame");
                }
                writeSelector.selectedKeys().clear();
                writeSelector.select(remMs);
            }
        }

        @Override
        public M3uaMessage receive(long timeoutMs) throws IOException {
            long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeoutMs));
            ByteArrayOutputStream partial = null;

            while (true) {
                if (peerShutdown.get()) return null;
                long remMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
                if (remMs <= 0) {
                    throw new SocketTimeoutException("Timed out after " + timeoutMs + " ms waiting for SCTP M3UA frame");
                }
                readSelector.selectedKeys().clear();
                int ready = readSelector.select(remMs);
                if (ready == 0) {
                    if (!channel.isOpen() || peerShutdown.get()) return null;
                    continue;
                }
                recvBuf.clear();
                MessageInfo info = channel.receive(recvBuf, peerShutdown, notificationHandler);
                if (peerShutdown.get()) return null;
                if (info == null) continue;
                if (info.bytes() < 0) return null;

                recvBuf.flip();
                if (recvBuf.remaining() == 0) continue;

                if (!info.isComplete()) {
                    if (partial == null) partial = new ByteArrayOutputStream(recvBuf.remaining() * 2);
                    if (partial.size() + recvBuf.remaining() > MAX_MESSAGE_SIZE) {
                        throw new IOException("SCTP M3UA message exceeds max size " + MAX_MESSAGE_SIZE);
                    }
                    byte[] chunk = new byte[recvBuf.remaining()];
                    recvBuf.get(chunk);
                    partial.write(chunk);
                    continue;
                }

                byte[] data;
                if (partial != null) {
                    if (partial.size() + recvBuf.remaining() > MAX_MESSAGE_SIZE) {
                        throw new IOException("SCTP M3UA message exceeds max size " + MAX_MESSAGE_SIZE);
                    }
                    byte[] tail = new byte[recvBuf.remaining()];
                    recvBuf.get(tail);
                    partial.write(tail);
                    data = partial.toByteArray();
                } else {
                    data = new byte[recvBuf.remaining()];
                    recvBuf.get(data);
                }
                return M3uaCodec.decode(data);
            }
        }

        @Override
        public SigtranScenario.Transport transport() { return SigtranScenario.Transport.SCTP; }

        @Override
        public String remoteAddress() { return remote; }

        @Override
        public void close() throws IOException {
            peerShutdown.set(true);
            readSelector.wakeup();
            writeSelector.wakeup();
            try { readSelector.close(); } catch (Exception ignored) {}
            try { writeSelector.close(); } catch (Exception ignored) {}
            channel.close();
        }
    }

    private static final class TcpServer implements Server {
        private final ServerSocket socket;

        TcpServer(ServerSocket socket) {
            this.socket = socket;
        }

        @Override
        public Connection accept() throws IOException {
            Socket client = socket.accept();
            client.setTcpNoDelay(true);
            return new TcpConnection(client);
        }

        @Override
        public int localPort() { return socket.getLocalPort(); }

        @Override
        public SigtranScenario.Transport transport() { return SigtranScenario.Transport.TCP; }

        @Override
        public void close() throws IOException { socket.close(); }
    }

    private static final class TcpConnection implements Connection {
        private final Socket socket;
        private final InputStream in;
        private final OutputStream out;
        private final String remote;

        TcpConnection(Socket socket) throws IOException {
            this.socket = socket;
            this.in = socket.getInputStream();
            this.out = socket.getOutputStream();
            this.remote = String.valueOf(socket.getRemoteSocketAddress());
        }

        @Override
        public synchronized void send(M3uaMessage message) throws IOException {
            out.write(M3uaCodec.encode(message));
            out.flush();
        }

        @Override
        public M3uaMessage receive(long timeoutMs) throws IOException {
            long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeoutMs));
            byte[] hdr = new byte[M3uaCodec.HEADER_LENGTH];
            socket.setSoTimeout(remainingMs(deadlineNs, timeoutMs));
            int first = in.read(hdr, 0, 1);
            if (first < 0) return null; // Clean EOF
            readFully(hdr, 1, M3uaCodec.HEADER_LENGTH - 1, deadlineNs, timeoutMs);

            int len = ((hdr[4] & 0xFF) << 24)
                    | ((hdr[5] & 0xFF) << 16)
                    | ((hdr[6] & 0xFF) << 8)
                    | (hdr[7] & 0xFF);
            if (len < M3uaCodec.HEADER_LENGTH || len > MAX_MESSAGE_SIZE) {
                throw new IOException("Invalid M3UA length: " + len);
            }
            byte[] full = new byte[len];
            System.arraycopy(hdr, 0, full, 0, M3uaCodec.HEADER_LENGTH);
            readFully(full, M3uaCodec.HEADER_LENGTH, len - M3uaCodec.HEADER_LENGTH, deadlineNs, timeoutMs);
            return M3uaCodec.decode(full);
        }

        private void readFully(byte[] buf, int off, int len, long deadlineNs, long totalTimeoutMs) throws IOException {
            int read = 0;
            while (read < len) {
                socket.setSoTimeout(remainingMs(deadlineNs, totalTimeoutMs));
                int r = in.read(buf, off + read, len - read);
                if (r < 0) throw new EOFException("Premature EOF reading M3UA frame");
                read += r;
            }
        }

        private static int remainingMs(long deadlineNs, long totalTimeoutMs) throws SocketTimeoutException {
            long remMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
            if (remMs <= 0) {
                throw new SocketTimeoutException("Timed out after " + totalTimeoutMs + " ms waiting for TCP M3UA frame");
            }
            return (int) Math.min(Integer.MAX_VALUE, remMs);
        }

        @Override
        public SigtranScenario.Transport transport() { return SigtranScenario.Transport.TCP; }

        @Override
        public String remoteAddress() { return remote; }

        @Override
        public void close() throws IOException { socket.close(); }
    }
}
