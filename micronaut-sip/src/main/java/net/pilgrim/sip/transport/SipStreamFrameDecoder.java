package net.pilgrim.sip.transport;

import net.pilgrim.sip.model.SipMessage;
import net.pilgrim.sip.model.SipTransport;
import net.pilgrim.sip.parser.SipParser;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Netty frame decoder for streaming TCP SIP connections (RFC 3261 Section 18.1.1).
 * Accumulates bytes until full SIP headers and Content-Length body octets are received.
 * Also handles TCP keep-alive CRLF ping sequences (RFC 5626).
 */
public class SipStreamFrameDecoder extends ByteToMessageDecoder {

    private static final Logger LOG = LoggerFactory.getLogger(SipStreamFrameDecoder.class);
    private static final Pattern CONTENT_LENGTH_PATTERN = Pattern.compile("(?im)^(?:Content-Length|l)\\s*:\\s*([^\\r\\n]+)");

    private final SipParser parser;
    private final SipTransport transport;

    public SipStreamFrameDecoder(SipParser parser) {
        this(parser, SipTransport.TCP);
    }

    public SipStreamFrameDecoder(SipParser parser, SipTransport transport) {
        this.parser = parser;
        this.transport = transport;
    }

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
        // 1. Skip any leading CRLF/LF keep-alive pings
        while (in.isReadable()) {
            byte b = in.getByte(in.readerIndex());
            if (b == '\r' || b == '\n') {
                in.readByte();
            } else {
                break;
            }
        }

        if (in.readableBytes() == 0) {
            return;
        }

        int readerIndex = in.readerIndex();
        int readableBytes = in.readableBytes();

        // 2. Search for header-body delimiter (\r\n\r\n or \n\n)
        int headerEnd = -1;
        int delimiterLength = 0;

        for (int i = readerIndex; i < readerIndex + readableBytes - 1; i++) {
            if (i + 3 < readerIndex + readableBytes &&
                    in.getByte(i) == '\r' && in.getByte(i + 1) == '\n' &&
                    in.getByte(i + 2) == '\r' && in.getByte(i + 3) == '\n') {
                headerEnd = i;
                delimiterLength = 4;
                break;
            } else if (in.getByte(i) == '\n' && in.getByte(i + 1) == '\n') {
                headerEnd = i;
                delimiterLength = 2;
                break;
            }
        }

        if (headerEnd == -1) {
            if (readableBytes > parser.getMaxMessageSizeBytes()) {
                LOG.warn("Rejecting oversized stream header frame ({} bytes > {} max) from {}",
                        readableBytes, parser.getMaxMessageSizeBytes(), ctx.channel().remoteAddress());
                in.skipBytes(readableBytes);
                ctx.close();
                return;
            }
            // Header block incomplete, wait for more chunks
            return;
        }

        int headerLength = headerEnd - readerIndex;
        String headerText = in.toString(readerIndex, headerLength, StandardCharsets.UTF_8);

        // 3. Extract Content-Length
        long contentLength = extractContentLength(headerText);
        if (contentLength < 0) {
            LOG.warn("Rejecting invalid or negative Content-Length ({}) from {}",
                    contentLength, ctx.channel().remoteAddress());
            in.skipBytes(readableBytes);
            ctx.close();
            return;
        }

        long totalMessageLength = (long) headerLength + delimiterLength + contentLength;

        if (totalMessageLength > parser.getMaxMessageSizeBytes()) {
            LOG.warn("Rejecting oversized stream SIP frame ({} bytes > {} max) from {}",
                    totalMessageLength, parser.getMaxMessageSizeBytes(), ctx.channel().remoteAddress());
            in.skipBytes(readableBytes);
            ctx.close();
            return;
        }

        if (readableBytes < totalMessageLength) {
            // Body bytes not fully received yet, wait for more chunks
            return;
        }

        // 4. We have the complete SIP message!
        byte[] fullMessageBytes = new byte[(int) totalMessageLength];
        in.readBytes(fullMessageBytes);

        try {
            InetSocketAddress remoteAddress = ctx.channel().remoteAddress() instanceof InetSocketAddress isa ? isa : null;
            SipMessage sipMessage = parser.parse(fullMessageBytes, remoteAddress);
            sipMessage.setTransport(this.transport);
            out.add(sipMessage);
        } catch (Exception e) {
            LOG.warn("Failed to parse stream SIP message from {}: {}", ctx.channel().remoteAddress(), e.getMessage());
        }
    }

    private long extractContentLength(String headerText) {
        Matcher matcher = CONTENT_LENGTH_PATTERN.matcher(headerText);
        if (matcher.find()) {
            try {
                long val = Long.parseLong(matcher.group(1).trim());
                if (val < 0 || val > Integer.MAX_VALUE) {
                    return -1;
                }
                return val;
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }
        return 0;
    }
}
