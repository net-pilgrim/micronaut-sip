package net.pilgrim.sip.parser;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import net.pilgrim.sip.model.SipHeaders;
import net.pilgrim.sip.model.SipMessage;
import net.pilgrim.sip.model.SipRequest;
import net.pilgrim.sip.model.SipResponse;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * Encodes SIP Requests and Responses into RFC 3261 formatted byte streams.
 * Supports zero-copy encoding directly into Netty ByteBuf instances.
 */
public class SipEncoder {

    private static final byte[] CRLF = new byte[]{'\r', '\n'};
    private static final byte[] COLON_SPACE = new byte[]{':', ' '};

    public byte[] encode(SipMessage message) {
        if (message == null) {
            throw new IllegalArgumentException("Cannot encode null SIP message");
        }

        byte[] body = message.getBody();
        int estimatedSize = 256 + (body != null ? body.length : 0);
        ByteBuf buf = Unpooled.buffer(estimatedSize);
        try {
            encode(message, buf);
            return ByteBufUtil.getBytes(buf);
        } finally {
            buf.release();
        }
    }

    public void encode(SipMessage message, ByteBuf out) {
        if (message == null) {
            throw new IllegalArgumentException("Cannot encode null SIP message");
        }

        // 1. Start line
        if (message.isRequest()) {
            SipRequest req = (SipRequest) message;
            String uri = req.getUri().toString();
            String version = req.getSipVersion();
            rejectCrlf(uri, "request URI");
            rejectCrlf(version, "SIP version");

            ByteBufUtil.writeUtf8(out, req.getMethod().name());
            out.writeByte(' ');
            ByteBufUtil.writeUtf8(out, uri);
            out.writeByte(' ');
            ByteBufUtil.writeUtf8(out, version);
            out.writeBytes(CRLF);
        } else {
            SipResponse res = (SipResponse) message;
            String version = res.getSipVersion();
            String reason = res.getReasonPhrase() != null ? res.getReasonPhrase() : "";
            rejectCrlf(version, "SIP version");
            rejectCrlf(reason, "reason phrase");

            ByteBufUtil.writeUtf8(out, version);
            out.writeByte(' ');
            ByteBufUtil.writeUtf8(out, String.valueOf(res.getStatusCode()));
            out.writeByte(' ');
            ByteBufUtil.writeUtf8(out, reason);
            out.writeBytes(CRLF);
        }

        // 2. Headers (emit computed Content-Length without mutating message.getHeaders())
        byte[] body = message.getBody();
        int bodyLen = (body != null) ? body.length : 0;

        for (Map.Entry<String, List<String>> entry : message.getHeaders().asMap().entrySet()) {
            String headerName = entry.getKey();
            if (SipHeaders.CONTENT_LENGTH.equalsIgnoreCase(headerName)) {
                continue;
            }
            rejectCrlf(headerName, "header name");
            for (String val : entry.getValue()) {
                rejectCrlf(val, "header value for " + headerName);
                ByteBufUtil.writeUtf8(out, headerName);
                out.writeBytes(COLON_SPACE);
                ByteBufUtil.writeUtf8(out, val);
                out.writeBytes(CRLF);
            }
        }
        ByteBufUtil.writeUtf8(out, SipHeaders.CONTENT_LENGTH);
        out.writeBytes(COLON_SPACE);
        ByteBufUtil.writeUtf8(out, String.valueOf(bodyLen));
        out.writeBytes(CRLF);

        // 3. Header-Body separator
        out.writeBytes(CRLF);

        // 4. Body
        if (bodyLen > 0) {
            out.writeBytes(body);
        }
    }

    private static void rejectCrlf(String value, String fieldName) {
        if (value != null && (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0)) {
            throw new IllegalArgumentException("CRLF characters are not permitted in SIP " + fieldName);
        }
    }

    public String encodeToString(SipMessage message) {
        return new String(encode(message), StandardCharsets.UTF_8);
    }
}
