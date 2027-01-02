package net.pilgrim.sip.client;

import net.pilgrim.sip.config.SipServerConfiguration;
import net.pilgrim.sip.dtmf.DtmfSignal;
import net.pilgrim.sip.model.*;
import net.pilgrim.sip.transport.strategy.SipTransportRegistry;
import net.pilgrim.sip.transport.strategy.SipTransportStrategy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Constructs and prepares outbound SIP requests ({@code ACK}, {@code PRACK}, {@code BYE},
 * {@code CANCEL}, {@code INFO}, {@code MESSAGE}), resolves transport selection, and formats
 * default RFC 3261 headers for {@link ReactiveSipClient}.
 */
final class SipClientRequestFactory {

    private static final int MAX_DIALOG_CSEQ_ENTRIES = 10_000;

    private final SipServerConfiguration configuration;
    private final SipTransportRegistry transportRegistry;
    private final AtomicLong cseqCounter = new AtomicLong(1);
    private final ConcurrentMap<String, AtomicLong> dialogCSeqCounters = new ConcurrentHashMap<>();

    SipClientRequestFactory(SipServerConfiguration configuration, SipTransportRegistry transportRegistry) {
        this.configuration = configuration;
        this.transportRegistry = transportRegistry;
    }

    void prepareHeaders(SipRequest request, SipTransport transport) {
        request.setTransport(transport);
        SipHeaders headers = request.getHeaders();
        SipTransportStrategy strategy = transportRegistry.get(transport);
        int localPort = strategy.getPort(configuration);
        String host = resolveClientHost();
        String hostPort = host + ":" + localPort;

        if (request.getCallId() == null) {
            headers.setCallId(UUID.randomUUID() + "@" + hostPort);
        }
        if (request.getFrom() == null) {
            headers.setFrom("<sip:client@" + hostPort + ">;tag=" + shortUuid());
        }
        if (request.getTo() == null) {
            headers.setTo("<" + request.getUri().toString() + ">");
        }
        if (request.getCSeq() == null) {
            headers.setCSeq(nextCSeqFor(request.getCallId(), 0) + " " + request.getMethodName());
        } else if (request.getCallId() != null) {
            long existing = extractCSeqNumber(request);
            if (existing > 0) {
                seedDialogCSeq(request.getCallId(), existing);
            }
        }
        if (headers.getVia() == null) {
            headers.addVia(strategy.formatViaHeader(host, localPort, newBranch(), true));
        }
        if (headers.getContact() == null && isDialogForming(request.getMethod())) {
            headers.setContact(strategy.formatContactUri(host, localPort, "client"));
        }
        if (!headers.contains(SipHeaders.MAX_FORWARDS)) {
            headers.setMaxForwards(70);
        }
        if (!headers.contains(SipHeaders.CONTENT_LENGTH)) {
            headers.setContentLength(request.getBody() != null ? request.getBody().length : 0);
        }
    }

    void ensureVia(SipRequest request, SipTransport transport, int localPort) {
        request.setTransport(transport);
        if (request.getHeaders().getVia() == null) {
            SipTransportStrategy strategy = transportRegistry.get(transport);
            request.getHeaders().addVia(strategy.formatViaHeader(resolveClientHost(), localPort, newBranch(), false));
        }
    }

    SipRequest buildAck(SipRequest originalInvite, SipResponse response, SipTransport transport) {
        return buildAck(originalInvite, response, transport, null, null);
    }

    SipRequest buildAck(SipRequest originalInvite,
                        SipResponse response,
                        SipTransport transport,
                        String body,
                        String contentType) {
        boolean is2xx = response.getStatusCode() >= 200 && response.getStatusCode() < 300;
        SipUri targetUri = is2xx ? resolveRemoteTarget(originalInvite, response) : originalInvite.getUri();
        SipRequest ack = new SipRequest(SipMethod.ACK, targetUri);
        ack.setTransport(transport);
        SipHeaders ackHeaders = ack.getHeaders();

        ackHeaders.setCallId(response.getCallId());
        ackHeaders.setFrom(response.getFrom());
        ackHeaders.setTo(response.getTo());
        ackHeaders.setCSeq(extractCSeqNumber(originalInvite) + " ACK");
        ackHeaders.setMaxForwards(70);
        if (is2xx) {
            applyRouteSet(ackHeaders, response);
        }

        SipTransportStrategy strategy = transportRegistry.get(transport);
        int localPort = strategy.getPort(configuration);
        // RFC 3261 §17.1.1.3: Non-2xx ACK is part of the INVITE transaction and reuses its Via branch
        String branch = (response.getStatusCode() >= 300) ? extractBranch(originalInvite) : null;
        if (branch == null || branch.isBlank()) {
            branch = newBranch();
        }
        ackHeaders.addVia(strategy.formatViaHeader(resolveClientHost(), localPort, branch, false));

        applyBody(ack, ackHeaders, body, contentType);
        return ack;
    }

    SipRequest buildPrack(SipRequest originalInvite,
                          SipResponse reliableProvisionalResponse,
                          SipTransport transport,
                          String body,
                          String contentType) {
        SipUri targetUri = resolveRemoteTarget(originalInvite, reliableProvisionalResponse);

        SipRequest prack = new SipRequest(SipMethod.PRACK, targetUri);
        prack.setTransport(transport);
        SipHeaders prackHeaders = prack.getHeaders();

        prackHeaders.setCallId(reliableProvisionalResponse.getCallId());
        prackHeaders.setFrom(reliableProvisionalResponse.getFrom());
        prackHeaders.setTo(reliableProvisionalResponse.getTo());
        prackHeaders.setCSeq(nextCSeqFor(reliableProvisionalResponse.getCallId(), extractCSeqNumber(originalInvite)) + " PRACK");
        prackHeaders.setMaxForwards(70);
        applyRouteSet(prackHeaders, reliableProvisionalResponse);

        String rseq = reliableProvisionalResponse.getHeaders().getRSeq();
        String origCSeq = reliableProvisionalResponse.getCSeq();
        if (rseq != null && origCSeq != null) {
            prackHeaders.setRAck(rseq.trim() + " " + origCSeq.trim());
        }

        applyBody(prack, prackHeaders, body, contentType);
        return prack;
    }

    SipRequest buildBye(SipRequest originalInvite, SipResponse okResponse) {
        SipUri targetUri = resolveRemoteTarget(originalInvite, okResponse);
        SipRequest bye = new SipRequest(SipMethod.BYE, targetUri);
        SipHeaders byeHeaders = bye.getHeaders();
        String callId = okResponse.getCallId();
        byeHeaders.setCallId(callId);
        byeHeaders.setFrom(okResponse.getFrom());
        byeHeaders.setTo(okResponse.getTo());
        byeHeaders.setCSeq(nextCSeqFor(callId, extractCSeqNumber(originalInvite)) + " BYE");
        byeHeaders.setMaxForwards(70);
        applyRouteSet(byeHeaders, okResponse);
        if (callId != null) {
            dialogCSeqCounters.remove(callId);
        }
        return bye;
    }

    SipRequest buildCancel(SipRequest originalInvite, SipTransport transport) {
        SipRequest cancel = new SipRequest(SipMethod.CANCEL, originalInvite.getUri());
        cancel.setTransport(transport);
        SipHeaders cancelHeaders = cancel.getHeaders();

        // RFC 3261 §9.1: Call-ID, To, From, CSeq number, and topmost Via MUST match INVITE
        cancelHeaders.setCallId(originalInvite.getCallId());
        cancelHeaders.setFrom(originalInvite.getFrom());
        cancelHeaders.setTo(originalInvite.getTo());
        long seq = originalInvite.getCSeqNumber() > 0 ? originalInvite.getCSeqNumber() : 1;
        cancelHeaders.setCSeq(seq + " CANCEL");
        cancelHeaders.setMaxForwards(70);

        String topVia = originalInvite.getHeaders().getVia();
        if (topVia != null) {
            cancelHeaders.addVia(topVia);
        }
        return cancel;
    }

    SipRequest buildDtmfInfo(SipRequest originalInvite, SipResponse okResponse, DtmfSignal signal, SipTransport transport) {
        SipUri targetUri = resolveRemoteTarget(originalInvite, okResponse);
        SipRequest info = new SipRequest(SipMethod.INFO, targetUri);
        info.setTransport(transport);
        SipHeaders headers = info.getHeaders();
        headers.setCallId(okResponse.getCallId());
        headers.setFrom(okResponse.getFrom());
        headers.setTo(okResponse.getTo());
        headers.setCSeq(nextCSeqFor(okResponse.getCallId(), extractCSeqNumber(originalInvite)) + " INFO");
        headers.setMaxForwards(70);
        applyRouteSet(headers, okResponse);
        info.setDtmf(signal);
        return info;
    }

    SipRequest buildDtmfMessage(String targetUri, DtmfSignal signal, SipTransport transport) {
        SipTransport tx = (transport != null) ? transport : SipTransport.UDP;
        SipTransportStrategy strategy = transportRegistry.get(tx);
        int localPort = strategy.getPort(configuration);
        SipRequest msg = SipRequest.builder(SipMethod.MESSAGE, targetUri)
                .from("<sip:client@" + resolveClientHost() + ":" + localPort + ">;tag=" + shortUuid())
                .to("<" + targetUri + ">")
                .callId("dtmf-msg-" + UUID.randomUUID())
                .dtmf(signal)
                .build();
        msg.setTransport(tx);
        return msg;
    }

    SipRequest buildRegister(String registrarDomain,
                             String user,
                             String contactUri,
                             int expiresSeconds,
                             String callId,
                             long cseq,
                             String fromTag,
                             SipTransport transport) {
        SipTransport tx = (transport != null) ? transport : SipTransport.UDP;
        String scheme = tx == SipTransport.TLS ? "sips" : "sip";
        String requestUri = scheme + ":" + registrarDomain;
        String aor = "<" + scheme + ":" + user + "@" + registrarDomain + ">";
        String tag = (fromTag != null && !fromTag.isBlank()) ? fromTag : shortUuid();

        SipRequest register = new SipRequest(SipMethod.REGISTER, SipUri.parse(requestUri));
        register.setTransport(tx);
        SipHeaders headers = register.getHeaders();
        headers.setTo(aor);
        headers.setFrom(aor + ";tag=" + tag);
        headers.setCallId(callId != null && !callId.isBlank() ? callId : "reg-" + user + "-" + UUID.randomUUID());
        headers.setCSeq(Math.max(1L, cseq) + " REGISTER");
        headers.setContact(contactUri);
        headers.set(SipHeaders.EXPIRES, String.valueOf(Math.max(0, expiresSeconds)));
        headers.setMaxForwards(70);
        headers.setContentLength(0);
        return register;
    }

    SipTransport resolveTransport(SipRequest request) {
        if (request == null) return SipTransport.UDP;

        SipUri uri = request.getUri();
        if (uri != null) {
            if ("sips".equalsIgnoreCase(uri.getScheme())) {
                return SipTransport.TLS;
            }
            String transportParam = uri.getParameter("transport");
            if (transportParam != null && !transportParam.isBlank()) {
                SipTransport fromUri = parseTransportToken(transportParam);
                if (fromUri == null) {
                    throw new IllegalArgumentException("Unsupported SIP transport parameter in URI: " + transportParam);
                }
                return fromUri;
            }
        }

        String via = request.getVia();
        if (via != null && !via.isBlank()) {
            return SipTransport.fromVia(via);
        }

        return request.getTransport() != null ? request.getTransport() : SipTransport.UDP;
    }

    static String extractBranch(SipRequest request) {
        String via = request.getVia();
        if (via == null) return null;
        int comma = via.indexOf(',');
        String topVia = comma != -1 ? via.substring(0, comma) : via;
        String lower = topVia.toLowerCase(Locale.ROOT);
        int idx = lower.indexOf("branch=");
        if (idx == -1) return null;
        int end = topVia.indexOf(';', idx);
        return (end != -1 ? topVia.substring(idx + 7, end) : topVia.substring(idx + 7)).trim();
    }

    private String resolveClientHost() {
        String advertised = configuration != null ? configuration.resolveAdvertisedIp() : null;
        return (advertised != null && !advertised.isBlank()) ? advertised : "127.0.0.1";
    }

    private static boolean isDialogForming(SipMethod method) {
        return method == SipMethod.INVITE || method == SipMethod.SUBSCRIBE || method == SipMethod.REFER;
    }

    private long nextCSeqFor(String callId, long minExisting) {
        if (callId == null || callId.isBlank()) {
            return cseqCounter.getAndIncrement();
        }
        if (dialogCSeqCounters.size() > MAX_DIALOG_CSEQ_ENTRIES) {
            dialogCSeqCounters.clear();
        }
        AtomicLong counter = dialogCSeqCounters.computeIfAbsent(callId, k -> new AtomicLong(Math.max(0, minExisting)));
        return counter.updateAndGet(cur -> Math.max(cur, minExisting) + 1);
    }

    private void seedDialogCSeq(String callId, long seq) {
        if (callId == null || callId.isBlank() || seq <= 0) return;
        dialogCSeqCounters.computeIfAbsent(callId, k -> new AtomicLong(seq))
                .accumulateAndGet(seq, Math::max);
    }

    private static SipUri resolveRemoteTarget(SipRequest originalInvite, SipResponse response) {
        if (response != null) {
            String contact = response.getContact();
            if (contact != null && !contact.isBlank()) {
                try {
                    SipUri extracted = SipUri.extractUri(contact);
                    if (extracted != null) return extracted;
                } catch (Exception ignored) {}
            }
        }
        return originalInvite.getUri();
    }

    /**
     * RFC 3261 §12.1.2 / §12.2.1.1: UAC reverses Record-Route headers from the dialog-establishing
     * response to construct the Route header set for in-dialog requests.
     */
    private static void applyRouteSet(SipHeaders targetHeaders, SipResponse response) {
        if (response == null) return;
        List<String> rawRecordRoutes = response.getHeaders().getAll(SipHeaders.RECORD_ROUTE);
        if (rawRecordRoutes.isEmpty()) return;

        List<String> routeEntries = new ArrayList<>();
        for (String headerVal : rawRecordRoutes) {
            for (String entry : splitHeaderValues(headerVal)) {
                if (!entry.isEmpty()) {
                    routeEntries.add(entry);
                }
            }
        }
        Collections.reverse(routeEntries);
        for (String route : routeEntries) {
            targetHeaders.add(SipHeaders.ROUTE, route);
        }
    }

    private static List<String> splitHeaderValues(String headerValue) {
        List<String> parts = new ArrayList<>();
        if (headerValue == null || headerValue.isBlank()) return parts;
        int start = 0;
        boolean inAngles = false;
        boolean inQuotes = false;
        for (int i = 0; i < headerValue.length(); i++) {
            char c = headerValue.charAt(i);
            if (c == '"' && (i == 0 || headerValue.charAt(i - 1) != '\\')) {
                inQuotes = !inQuotes;
            } else if (!inQuotes && c == '<') {
                inAngles = true;
            } else if (!inQuotes && c == '>') {
                inAngles = false;
            } else if (!inQuotes && !inAngles && c == ',') {
                parts.add(headerValue.substring(start, i).trim());
                start = i + 1;
            }
        }
        parts.add(headerValue.substring(start).trim());
        return parts;
    }

    private static long extractCSeqNumber(SipRequest request) {
        if (request.getCSeq() != null) {
            String[] parts = request.getCSeq().trim().split("\\s+");
            try {
                return Long.parseLong(parts[0]);
            } catch (NumberFormatException ignored) {}
        }
        return 1;
    }

    private static void applyBody(SipRequest req, SipHeaders headers, String body, String contentType) {
        if (body != null && !body.isEmpty()) {
            req.setBody(body);
            if (contentType != null && !contentType.isEmpty()) {
                headers.setContentType(contentType);
            }
        } else {
            headers.setContentLength(0);
        }
    }

    private static String newBranch() {
        return "z9hG4bK" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static String shortUuid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static SipTransport parseTransportToken(String transportToken) {
        if (transportToken == null || transportToken.isBlank()) return null;
        return switch (transportToken.trim().toUpperCase(Locale.ROOT)) {
            case "UDP" -> SipTransport.UDP;
            case "TCP" -> SipTransport.TCP;
            case "TLS" -> SipTransport.TLS;
            case "WS" -> SipTransport.WS;
            case "WSS" -> SipTransport.WSS;
            default -> null;
        };
    }
}
