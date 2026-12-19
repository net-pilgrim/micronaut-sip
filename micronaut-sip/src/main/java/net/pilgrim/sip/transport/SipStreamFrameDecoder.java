package net.pilgrim.sip.transport;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;
import net.pilgrim.sip.model.SipMessage;
import net.pilgrim.sip.model.SipTransport;
import net.pilgrim.sip.parser.SipParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Netty frame decoder for streaming TCP/TLS SIP connections (RFC 3261 §18.3).
 * Uses incremental O(N) header delimiter scanning, enforces mandatory unique Content-Length,
 * unfolds folded Content-Length headers, and handles RFC 5626 CRLF keep-alives.
 */
public class SipStreamFrameDecoder extends ByteToMessageDecoder {

    private static final Logger LOG = LoggerFactory.getLogger(SipStreamFrameDecoder.class);
    private static final Pattern HEADER_FOLD_PATTERN = Pattern.compile("\\r?\\n[ \\t]+");
    private static final Pattern CONTENT_LENGTH_PATTERN = Pattern.compile("(?im)^(?:Content-Length|l)\\s*:\\s*([^\\r\\n]*)");

    private final SipParser parser;
    private final SipTransport transport;

    // Incremental per-frame state to avoid O(N^2) rescanning and header re-allocation across chunks
    private int scanOffset = 0;
    private int headerLength = -1;
    private int delimiterLength = 0;
    private long expectedContentLength = -1;

    public SipStreamFrameDecoder(SipParser parser) {
        this(parser, SipTransport.TCP);
    }

    public SipStreamFrameDecoder(SipParser parser, SipTransport transport) {
        this.parser = parser;
        this.transport = transport;
    }

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
        if (headerLength == -1) {
            // 1. Skip leading CRLF/LF keep-alive pings before the start of a frame
            if (scanOffset == 0) {
                while (in.isReadable()) {
                    byte b = in.getByte(in.readerIndex());
                    if (b == '\r' || b == '\n') {
                        in.readByte();
                    } else {
                        break;
                    }
                }
                if (!in.isReadable()) {
                    return;
                }
            }

            int readerIndex = in.readerIndex();
            int readableBytes = in.readableBytes();
            int searchStart = readerIndex + Math.max(0, scanOffset - 3);
            int searchLimit = readerIndex + readableBytes - 1;

            // 2. Incrementally search for header-body delimiter (\r\n\r\n or \n\n)
            int foundHeaderEnd = -1;
            int foundDelimLen = 0;
            for (int i = searchStart; i < searchLimit; i++) {
                if (i + 3 < readerIndex + readableBytes
                        && in.getByte(i) == '\r' && in.getByte(i + 1) == '\n'
                        && in.getByte(i + 2) == '\r' && in.getByte(i + 3) == '\n') {
                    foundHeaderEnd = i;
                    foundDelimLen = 4;
                    break;
                } else if (in.getByte(i) == '\n' && in.getByte(i + 1) == '\n') {
                    foundHeaderEnd = i;
                    foundDelimLen = 2;
                    break;
                }
            }

            if (foundHeaderEnd == -1) {
                scanOffset = readableBytes;
                if (readableBytes > parser.getMaxMessageSizeBytes()) {
                    LOG.warn("Rejecting oversized stream header frame ({} bytes > {} max) from {}",
                            readableBytes, parser.getMaxMessageSizeBytes(), ctx.channel().remoteAddress());
                    rejectAndClose(ctx, in);
                }
                return;
            }

            headerLength = foundHeaderEnd - readerIndex;
            delimiterLength = foundDelimLen;
            String headerText = in.toString(readerIndex, headerLength, StandardCharsets.UTF_8);

            // 3. Extract and validate mandatory unique Content-Length (RFC 3261 §18.3 / anti-smuggling)
            long contentLength = extractContentLength(headerText);
            if (contentLength < 0) {
                LOG.warn("Rejecting stream SIP frame with missing, duplicate, or invalid Content-Length from {}",
                        ctx.channel().remoteAddress());
                rejectAndClose(ctx, in);
                return;
            }

            long totalMessageLength = (long) headerLength + delimiterLength + contentLength;
            if (totalMessageLength > parser.getMaxMessageSizeBytes()) {
                LOG.warn("Rejecting oversized stream SIP frame ({} bytes > {} max) from {}",
                        totalMessageLength, parser.getMaxMessageSizeBytes(), ctx.channel().remoteAddress());
                rejectAndClose(ctx, in);
                return;
            }

            expectedContentLength = contentLength;
        }

        int totalMessageLength = (int) ((long) headerLength + delimiterLength + expectedContentLength);
        if (in.readableBytes() < totalMessageLength) {
            return;
        }

        // 4. Complete SIP message received
        byte[] fullMessageBytes = new byte[totalMessageLength];
        in.readBytes(fullMessageBytes);
        resetFrameState();

        try {
            InetSocketAddress remoteAddress = ctx.channel().remoteAddress() instanceof InetSocketAddress isa ? isa : null;
            SipMessage sipMessage = parser.parse(fullMessageBytes, remoteAddress);
            sipMessage.setTransport(this.transport);
            out.add(sipMessage);
        } catch (Exception e) {
            LOG.warn("Failed to parse stream SIP message from {}: {}", ctx.channel().remoteAddress(), e.getMessage());
        }
    }

    private void rejectAndClose(ChannelHandlerContext ctx, ByteBuf in) {
        in.skipBytes(in.readableBytes());
        resetFrameState();
        ctx.close();
    }

    private void resetFrameState() {
        scanOffset = 0;
        headerLength = -1;
        delimiterLength = 0;
        expectedContentLength = -1;
    }

    /**
     * Parses mandatory Content-Length after unfolding RFC 3261 folded continuation lines.
     * Returns -1 if missing, duplicated, negative, non-numeric, or overflowing int.
     */
    private long extractContentLength(String headerText) {
        String unfolded = HEADER_FOLD_PATTERN.matcher(headerText).replaceAll(" ");
        Matcher matcher = CONTENT_LENGTH_PATTERN.matcher(unfolded);
        long value = -1;
        int count = 0;
        while (matcher.find()) {
            count++;
            if (count > 1) {
                return -1; // Reject duplicate/conflicting Content-Length (smuggling defense)
            }
            String raw = matcher.group(1).trim();
            if (raw.isEmpty()) {
                return -1;
            }
            try {
                long parsed = Long.parseLong(raw);
                if (parsed < 0 || parsed > Integer.MAX_VALUE) {
                    return -1;
                }
                value = parsed;
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }
        return count == 1 ? value : -1; // Missing Content-Length is invalid on stream transports (RFC 3261 §18.3)
    }
}
