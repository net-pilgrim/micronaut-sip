package net.pilgrim.sgw.m3ua;

import com.sun.nio.sctp.MessageInfo;
import com.sun.nio.sctp.SctpChannel;
import com.sun.nio.sctp.SctpServerChannel;
import net.pilgrim.sgw.asn1.tcap.TcapBerCodec;
import net.pilgrim.sgw.m3ua.sccp.SccpCodec;
import net.pilgrim.sgw.m3ua.sccp.SccpMessage;
import net.pilgrim.sgw.model.TcapComponent;
import net.pilgrim.sgw.model.TcapMessage;
import net.pilgrim.sgw.model.TcapMessageType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

class M3uaClientTest {

    private ServerSocket serverSocket;
    private Thread serverThread;
    private int port;
    private volatile boolean running = true;

    @BeforeEach
    void setupServer() throws Exception {
        serverSocket = new ServerSocket(0);
        port = serverSocket.getLocalPort();
        running = true;

        serverThread = new Thread(() -> {
            try {
                Socket client = serverSocket.accept();
                InputStream in = client.getInputStream();
                OutputStream out = client.getOutputStream();

                byte[] header = new byte[8];
                while (running) {
                    int r = in.read(header);
                    if (r < 8) break;

                    int len = ((header[4] & 0xFF) << 24) |
                            ((header[5] & 0xFF) << 16) |
                            ((header[6] & 0xFF) << 8) |
                            (header[7] & 0xFF);

                    byte[] full = new byte[len];
                    System.arraycopy(header, 0, full, 0, 8);
                    int remaining = len - 8;
                    int readTotal = 0;
                    while (readTotal < remaining) {
                        int readBytes = in.read(full, 8 + readTotal, remaining - readTotal);
                        if (readBytes < 0) break;
                        readTotal += readBytes;
                    }

                    M3uaMessage received = M3uaCodec.decode(full);
                    if (received.getMessageClass() == M3uaMessage.CLASS_ASPSM && received.getMessageType() == M3uaMessage.TYPE_ASPUP) {
                        out.write(M3uaCodec.encode(M3uaMessage.aspUpAck()));
                        out.flush();
                    } else if (received.getMessageClass() == M3uaMessage.CLASS_ASPTM && received.getMessageType() == M3uaMessage.TYPE_ASPAC) {
                        out.write(M3uaCodec.encode(M3uaMessage.aspActiveAck()));
                        out.flush();
                    } else if (received.getMessageClass() == M3uaMessage.CLASS_TRANSFER && received.getMessageType() == M3uaMessage.TYPE_DATA) {
                        // Extract TCAP from SCCP
                        byte[] protoData = received.findParameter(M3uaParameter.TAG_PROTOCOL_DATA).get().getValue();
                        byte[] sccpBytes = new byte[protoData.length - 12];
                        System.arraycopy(protoData, 12, sccpBytes, 0, sccpBytes.length);

                        SccpMessage sccp = SccpCodec.decode(sccpBytes);
                        TcapMessage begin = TcapBerCodec.decode(sccp.getUserData());

                        // Simulate SCP response: TC_CONTINUE with Connect
                        TcapComponent connectComp = TcapComponent.invoke(2, "connect", Map.of(
                                "destinationRoutingAddress", "33140009999"
                        ));
                        TcapMessage continueResp = TcapMessage.continueDialogue("00000002", begin.getOtid(), List.of(connectComp));

                        byte[] tcapResp = TcapBerCodec.encode(continueResp);
                        SccpMessage sccpResp = SccpMessage.udt(146, 147, tcapResp);
                        M3uaMessage dataResp = M3uaMessage.data(2, 1, 3, 2, 0, 0, SccpCodec.encode(sccpResp));

                        out.write(M3uaCodec.encode(dataResp));
                        out.flush();
                    }
                }
                client.close();
            } catch (Exception ignored) {}
        });
        serverThread.setDaemon(true);
        serverThread.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        running = false;
        if (serverSocket != null) serverSocket.close();
    }

    @Test
    void testM3uaHandshakeAndInitialDpExchange() throws Exception {
        try (M3uaClient client = new M3uaClient("127.0.0.1", port)) {
            client.start().get(3, TimeUnit.SECONDS);
            assertEquals(M3uaClient.State.ACTIVE, client.getState());

            CompletableFuture<TcapMessage> respFuture = client.sendInitialDp(1, "800123456", "33612345678");
            TcapMessage resp = respFuture.get(3, TimeUnit.SECONDS);

            assertNotNull(resp);
            assertEquals(TcapMessageType.TC_CONTINUE, resp.getType());
            assertEquals(1, resp.getComponents().size());
            assertEquals("connect", resp.getComponents().get(0).getOperation());
        }
    }

    @Test
    void testRejectsOversizedM3uaFrameWithoutOom() throws Exception {
        try (ServerSocket maliciousServer = new ServerSocket(0)) {
            int maliciousPort = maliciousServer.getLocalPort();
            CountDownLatch sentLatch = new CountDownLatch(1);
            Thread t = new Thread(() -> {
                try (Socket s = maliciousServer.accept()) {
                    // Send a header claiming 0x7FFFFFF0 (~2 GB) length
                    byte[] maliciousHeader = new byte[]{1, 0, 3, 1, 0x7F, (byte) 0xFF, (byte) 0xFF, (byte) 0xF0};
                    s.getOutputStream().write(maliciousHeader);
                    s.getOutputStream().flush();
                    sentLatch.countDown();
                    s.getInputStream().read();
                } catch (Exception ignored) {}
            });
            t.setDaemon(true);
            t.start();

            try (M3uaClient client = new M3uaClient("127.0.0.1", maliciousPort)) {
                client.start();
                assertTrue(sentLatch.await(3, TimeUnit.SECONDS));
                // Client receive loop should reject the frame and transition to CLOSED without OOM
                long deadline = System.currentTimeMillis() + 3000;
                while (client.getState() != M3uaClient.State.CLOSED && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20);
                }
                assertEquals(M3uaClient.State.CLOSED, client.getState());
            }
        }
    }

    @Test
    void testM3uaCodecRejectsInvalidHeaderLength() {
        byte[] tooSmall = new byte[]{1, 0, 3, 1, 0, 0, 0, 4};
        assertThrows(IllegalArgumentException.class, () -> M3uaCodec.decode(tooSmall));

        byte[] negativeLen = new byte[]{1, 0, 3, 1, (byte) 0x80, 0, 0, 8};
        assertThrows(IllegalArgumentException.class, () -> M3uaCodec.decode(negativeLen));
    }

    @Test
    void testUnmatchedDtidDoesNotHijackPendingTransactionAndCloseFailsPending() throws Exception {
        try (ServerSocket wrongDtidServer = new ServerSocket(0)) {
            int srvPort = wrongDtidServer.getLocalPort();
            Thread t = new Thread(() -> {
                try (Socket s = wrongDtidServer.accept()) {
                    InputStream in = s.getInputStream();
                    OutputStream out = s.getOutputStream();
                    byte[] hdr = new byte[8];
                    while (in.read(hdr) == 8) {
                        int len = ((hdr[4] & 0xFF) << 24) | ((hdr[5] & 0xFF) << 16)
                                | ((hdr[6] & 0xFF) << 8) | (hdr[7] & 0xFF);
                        byte[] full = new byte[len];
                        System.arraycopy(hdr, 0, full, 0, 8);
                        int got = 0;
                        while (got < len - 8) {
                            int r = in.read(full, 8 + got, (len - 8) - got);
                            if (r < 0) return;
                            got += r;
                        }
                        M3uaMessage m = M3uaCodec.decode(full);
                        if (m.getMessageClass() == M3uaMessage.CLASS_ASPSM && m.getMessageType() == M3uaMessage.TYPE_ASPUP) {
                            out.write(M3uaCodec.encode(M3uaMessage.aspUpAck()));
                            out.flush();
                        } else if (m.getMessageClass() == M3uaMessage.CLASS_ASPTM && m.getMessageType() == M3uaMessage.TYPE_ASPAC) {
                            out.write(M3uaCodec.encode(M3uaMessage.aspActiveAck()));
                            out.flush();
                        } else if (m.getMessageClass() == M3uaMessage.CLASS_TRANSFER && m.getMessageType() == M3uaMessage.TYPE_DATA) {
                            // Deliberately reply with WRONG DTID "deadbeef"
                            TcapMessage wrong = TcapMessage.continueDialogue("00000009", "deadbeef", List.of());
                            SccpMessage sccp = SccpMessage.udt(146, 147, TcapBerCodec.encode(wrong));
                            out.write(M3uaCodec.encode(M3uaMessage.data(2, 1, 3, 2, 0, 0, SccpCodec.encode(sccp))));
                            out.flush();
                        }
                    }
                } catch (Exception ignored) {}
            });
            t.setDaemon(true);
            t.start();

            try (M3uaClient client = new M3uaClient("127.0.0.1", srvPort)) {
                client.setTransactionTimeoutMs(250);
                client.start().get(3, TimeUnit.SECONDS);

                // Wrong DTID must NOT hijack this transaction -> must time out and clean up
                CompletableFuture<TcapMessage> f1 = client.sendInitialDp(1, "111", "222");
                ExecutionException timeoutEx = assertThrows(ExecutionException.class, () -> f1.get(2, TimeUnit.SECONDS));
                assertInstanceOf(TimeoutException.class, timeoutEx.getCause());
                assertEquals(0, client.getPendingTransactionCount());

                // Closing client must fail in-flight pending transactions immediately
                client.setTransactionTimeoutMs(10_000);
                CompletableFuture<TcapMessage> f2 = client.sendInitialDp(1, "333", "444");
                client.close();
                ExecutionException closeEx = assertThrows(ExecutionException.class, () -> f2.get(1, TimeUnit.SECONDS));
                assertInstanceOf(java.io.IOException.class, closeEx.getCause());
                assertEquals(0, client.getPendingTransactionCount());
            }
        }
    }

    @Test
    void testNativeSctpHandshakeAndInitialDpDialogue() throws Exception {
        SctpServerChannel sctpServer;
        try {
            sctpServer = SctpServerChannel.open();
        } catch (UnsupportedOperationException | UnsatisfiedLinkError e) {
            Assumptions.assumeTrue(false, "Native SCTP unavailable in this runtime: " + e.getMessage());
            return;
        }

        try (SctpServerChannel srv = sctpServer) {
            srv.bind(new InetSocketAddress("127.0.0.1", 0));
            int sctpPort = ((InetSocketAddress) srv.getAllLocalAddresses().iterator().next()).getPort();

            Thread t = new Thread(() -> {
                try (SctpChannel ch = srv.accept()) {
                    ByteBuffer buf = ByteBuffer.allocate(65536);
                    while (true) {
                        buf.clear();
                        MessageInfo info = ch.receive(buf, null, null);
                        if (info == null || info.bytes() < 0) break;
                        buf.flip();
                        if (buf.remaining() < M3uaCodec.HEADER_LENGTH) continue;
                        byte[] data = new byte[buf.remaining()];
                        buf.get(data);
                        M3uaMessage m = M3uaCodec.decode(data);
                        MessageInfo outInfo = MessageInfo.createOutgoing(null, 0);
                        outInfo.payloadProtocolID(3);
                        if (m.getMessageClass() == M3uaMessage.CLASS_ASPSM && m.getMessageType() == M3uaMessage.TYPE_ASPUP) {
                            ch.send(ByteBuffer.wrap(M3uaCodec.encode(M3uaMessage.aspUpAck())), outInfo);
                        } else if (m.getMessageClass() == M3uaMessage.CLASS_ASPTM && m.getMessageType() == M3uaMessage.TYPE_ASPAC) {
                            ch.send(ByteBuffer.wrap(M3uaCodec.encode(M3uaMessage.aspActiveAck())), outInfo);
                        } else if (m.getMessageClass() == M3uaMessage.CLASS_TRANSFER && m.getMessageType() == M3uaMessage.TYPE_DATA) {
                            byte[] protoData = m.findParameter(M3uaParameter.TAG_PROTOCOL_DATA).orElseThrow().getValue();
                            byte[] sccpBytes = new byte[protoData.length - 12];
                            System.arraycopy(protoData, 12, sccpBytes, 0, sccpBytes.length);
                            TcapMessage begin = TcapBerCodec.decode(SccpCodec.decode(sccpBytes).getUserData());
                            TcapComponent connectComp = TcapComponent.invoke(1, "connect", Map.of(
                                    "destinationRoutingAddress", "33140001234"
                            ));
                            TcapMessage resp = TcapMessage.continueDialogue("a0000001", begin.getOtid(), List.of(connectComp));
                            SccpMessage sccpResp = SccpMessage.udt(146, 147, TcapBerCodec.encode(resp));
                            M3uaMessage dataResp = M3uaMessage.data(2, 1, 3, 2, 0, 0, SccpCodec.encode(sccpResp));
                            ch.send(ByteBuffer.wrap(M3uaCodec.encode(dataResp)), outInfo);
                        }
                    }
                } catch (Exception ignored) {}
            });
            t.setDaemon(true);
            t.start();

            try (M3uaClient client = new M3uaClient("127.0.0.1", sctpPort, M3uaClient.Transport.SCTP, 1, 2, 147, 146)) {
                client.start().get(3, TimeUnit.SECONDS);
                assertEquals(M3uaClient.State.ACTIVE, client.getState());
                assertEquals(M3uaClient.Transport.SCTP, client.getActiveTransport());

                TcapMessage resp = client.sendInitialDp(1, "33612345678", "33698765432").get(3, TimeUnit.SECONDS);
                assertEquals(TcapMessageType.TC_CONTINUE, resp.getType());
                assertEquals("connect", resp.getComponents().get(0).getOperation());
                assertEquals("33140001234", resp.getComponents().get(0).getParameters().get("destinationRoutingAddress"));
            }
        }
    }
}
