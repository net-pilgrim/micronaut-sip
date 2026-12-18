package net.pilgrim.sip.sdp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * RFC 3264 / RFC 4566 SDP offer/answer negotiator.
 */
public final class SdpNegotiator {

    private static final Set<String> DIRECTION_ATTRIBUTES = Set.of("sendrecv", "sendonly", "recvonly", "inactive");

    private final SdpParser parser = new SdpParser();
    private final String localAddress;
    private final int localAudioPort;
    private final String originUsername;
    private final String sessionName;
    private final String mediaProtocol;
    private final List<String> supportedPayloadTypes;
    private final Map<String, String> defaultRtpMaps;
    private final Set<String> supportedEncodings;
    private final long sessionId;
    private final AtomicLong sessionVersion = new AtomicLong(0);

    public SdpNegotiator() {
        this("127.0.0.1", 49170, "MicronautSIP", "Call", "RTP/AVP",
                List.of("0", "8"),
                Map.of(
                        "0", "PCMU/8000",
                        "8", "PCMA/8000",
                        "96", "opus/48000/2"
                ));
    }

    public SdpNegotiator(String localAddress) {
        this(localAddress, 49170, "MicronautSIP", "Call", "RTP/AVP",
                List.of("0", "8"),
                Map.of(
                        "0", "PCMU/8000",
                        "8", "PCMA/8000",
                        "96", "opus/48000/2"
                ));
    }

    public SdpNegotiator(String localAddress,
                         int localAudioPort,
                         String originUsername,
                         String sessionName,
                         String mediaProtocol,
                         List<String> supportedPayloadTypes,
                         Map<String, String> defaultRtpMaps) {
        this.localAddress = (localAddress == null || localAddress.isBlank()) ? "127.0.0.1" : localAddress.trim();
        this.localAudioPort = localAudioPort > 0 ? localAudioPort : 49170;
        this.originUsername = (originUsername == null || originUsername.isBlank()) ? "MicronautSIP" : originUsername.trim();
        this.sessionName = (sessionName == null || sessionName.isBlank()) ? "Call" : sessionName.trim();
        this.mediaProtocol = (mediaProtocol == null || mediaProtocol.isBlank()) ? "RTP/AVP" : mediaProtocol.trim();
        this.supportedPayloadTypes = supportedPayloadTypes == null || supportedPayloadTypes.isEmpty()
                ? List.of("0")
                : List.copyOf(supportedPayloadTypes);
        this.defaultRtpMaps = defaultRtpMaps == null ? Map.of() : new LinkedHashMap<>(defaultRtpMaps);
        this.supportedEncodings = buildSupportedEncodings(this.supportedPayloadTypes, this.defaultRtpMaps);
        this.sessionId = System.currentTimeMillis();
    }

    public String getLocalAddress() {
        return localAddress;
    }

    public SdpMessage parse(String sdpText) {
        return parser.parse(sdpText);
    }

    public String createOffer() {
        return createOffer(this.localAudioPort, this.localAddress);
    }

    public String createOffer(int localPort) {
        return createOffer(localPort, this.localAddress);
    }

    public String createOffer(int localPort, String localAddress) {
        SdpMessage offer = createBaseLocalMessage(localAddress);
        SdpMessage.MediaDescription media = new SdpMessage.MediaDescription(
                "audio",
                localPort > 0 ? localPort : localAudioPort,
                mediaProtocol,
                supportedPayloadTypes
        );
        for (String payloadType : supportedPayloadTypes) {
            String rtpMap = defaultRtpMaps.get(payloadType);
            if (rtpMap != null) {
                media.addAttribute("rtpmap:" + payloadType + " " + rtpMap);
            }
        }
        media.addAttribute("sendrecv");
        offer.addMediaDescription(media);
        return offer.toSdpString();
    }

    public String createAnswer(String offerSdp) {
        return createAnswer(parse(offerSdp), this.localAudioPort, this.localAddress);
    }

    public String createAnswer(String offerSdp, int localPort) {
        return createAnswer(parse(offerSdp), localPort, this.localAddress);
    }

    public String createAnswer(String offerSdp, int localPort, String localAddress) {
        if (offerSdp == null || offerSdp.isBlank()) {
            return createOffer(localPort, localAddress);
        }
        return createAnswer(parse(offerSdp), localPort, localAddress);
    }

    public String createAnswer(SdpMessage offer) {
        return createAnswer(offer, this.localAudioPort, this.localAddress);
    }

    public String createAnswer(SdpMessage offer, int localPort) {
        return createAnswer(offer, localPort, this.localAddress);
    }

    /**
     * Negotiates an RFC 3264 answer and returns {@link Optional#empty()} when no offered media stream
     * can be accepted (e.g., so callers can emit {@code 488 Not Acceptable Here}).
     */
    public Optional<String> tryCreateAnswer(SdpMessage offer, int localPort, String localAddress) {
        if (offer == null || offer.getMediaDescriptions().isEmpty()) {
            return Optional.empty();
        }
        AnswerResult result = buildAnswer(offer, localPort, localAddress);
        return result.acceptedAnyStream ? Optional.of(result.answer.toSdpString()) : Optional.empty();
    }

    public String createAnswer(SdpMessage offer, int localPort, String localAddress) {
        if (offer == null) {
            return createOffer(localPort, localAddress);
        }
        if (offer.getMediaDescriptions().isEmpty()) {
            return createOffer(localPort, localAddress);
        }
        return buildAnswer(offer, localPort, localAddress).answer.toSdpString();
    }

    private record AnswerResult(SdpMessage answer, boolean acceptedAnyStream) {}

    private AnswerResult buildAnswer(SdpMessage offer, int localPort, String localAddress) {
        SdpMessage answer = createBaseLocalMessage(localAddress);
        boolean audioAccepted = false;
        int effectiveLocalPort = localPort > 0 ? localPort : localAudioPort;

        for (SdpMessage.MediaDescription offered : offer.getMediaDescriptions()) {
            String offeredProtocol = (offered.getProtocol() == null || offered.getProtocol().isBlank())
                    ? mediaProtocol
                    : offered.getProtocol();

            // RFC 3264 §6: every offered m= line must have a corresponding m= line in exact order.
            // Reject port 0, non-audio streams, duplicate audio streams, or unsupported profiles (e.g. SRTP/SAVPF).
            if (offered.getPort() == 0
                    || !"audio".equalsIgnoreCase(offered.getMedia())
                    || audioAccepted
                    || !isSupportedProtocol(offeredProtocol)) {
                answer.addMediaDescription(buildRejectedMedia(offered, offeredProtocol));
                continue;
            }

            Map<String, String> offeredRtpMaps = parseRtpMaps(offered.getAttributes());
            List<String> acceptedPayloads = negotiatePayloadTypes(offered.getFormats(), offeredRtpMaps);
            if (acceptedPayloads.isEmpty()) {
                answer.addMediaDescription(buildRejectedMedia(offered, offeredProtocol));
                continue;
            }

            audioAccepted = true;
            SdpMessage.MediaDescription mediaAnswer = new SdpMessage.MediaDescription(
                    "audio",
                    effectiveLocalPort,
                    offeredProtocol,
                    acceptedPayloads
            );

            for (String payloadType : acceptedPayloads) {
                String rtpMap = offeredRtpMaps.get(payloadType);
                if (rtpMap == null) {
                    rtpMap = defaultRtpMaps.get(payloadType);
                }
                if (rtpMap != null) {
                    mediaAnswer.addAttribute("rtpmap:" + payloadType + " " + rtpMap);
                }
            }

            // Preserve matching a=fmtp:<pt> and a=ptime: from offer
            Set<String> acceptedSet = new LinkedHashSet<>(acceptedPayloads);
            for (String attr : offered.getAttributes()) {
                String lower = attr.toLowerCase(Locale.ROOT);
                if (lower.startsWith("fmtp:")) {
                    int sp = attr.indexOf(' ');
                    if (sp > "fmtp:".length()) {
                        String pt = attr.substring("fmtp:".length(), sp).trim();
                        if (acceptedSet.contains(pt)) {
                            mediaAnswer.addAttribute(attr);
                        }
                    }
                } else if (lower.startsWith("ptime:")) {
                    mediaAnswer.addAttribute(attr);
                }
            }

            mediaAnswer.addAttribute(resolveAnswerDirection(offer, offered));
            answer.addMediaDescription(mediaAnswer);
        }

        return new AnswerResult(answer, audioAccepted);
    }

    private SdpMessage.MediaDescription buildRejectedMedia(SdpMessage.MediaDescription offered, String protocol) {
        List<String> formats = offered.getFormats().isEmpty()
                ? List.of("0")
                : List.of(offered.getFormats().get(0));
        return new SdpMessage.MediaDescription(offered.getMedia(), 0, protocol, formats);
    }

    private boolean isSupportedProtocol(String offeredProtocol) {
        if (offeredProtocol.equalsIgnoreCase(mediaProtocol)) {
            return true;
        }
        // Standard plain RTP/AVP negotiator also accepts RTP/AVPF (non-encrypted feedback profile),
        // but rejects SAVP/SAVPF/DTLS-SRTP unless explicitly configured as mediaProtocol.
        return "RTP/AVP".equalsIgnoreCase(mediaProtocol) && "RTP/AVPF".equalsIgnoreCase(offeredProtocol);
    }

    private SdpMessage createBaseLocalMessage(String addr) {
        String effectiveAddress = (addr == null || addr.isBlank()) ? this.localAddress : addr.trim();
        String addrType = effectiveAddress.indexOf(':') >= 0 ? "IP6" : "IP4";
        long version = sessionVersion.incrementAndGet();
        SdpMessage message = new SdpMessage();
        message.setVersion("0");
        message.setOrigin(originUsername + " " + sessionId + " " + version + " IN " + addrType + " " + effectiveAddress);
        message.setSessionName(sessionName);
        message.setConnection("IN " + addrType + " " + effectiveAddress);
        message.setTiming("0 0");
        return message;
    }

    private List<String> negotiatePayloadTypes(List<String> offeredPayloadTypes, Map<String, String> offeredRtpMaps) {
        if (offeredPayloadTypes == null || offeredPayloadTypes.isEmpty()) {
            return List.of();
        }
        List<String> acceptedAudio = new ArrayList<>();
        List<String> acceptedEvents = new ArrayList<>();

        for (String payload : offeredPayloadTypes) {
            int ptNum = parsePayloadNumber(payload);
            String offeredMap = offeredRtpMaps.get(payload);
            if (ptNum >= 96 && ptNum <= 127) {
                // RFC 3264 §6.1: dynamic payload types MUST be matched by a=rtpmap encoding/clock-rate, not number.
                if (offeredMap == null) {
                    continue;
                }
                String normalized = normalizeEncoding(offeredMap);
                if (normalized.startsWith("telephone-event/")) {
                    acceptedEvents.add(payload);
                } else if (supportedEncodings.contains(normalized)) {
                    acceptedAudio.add(payload);
                }
            } else {
                if (supportedPayloadTypes.contains(payload)) {
                    acceptedAudio.add(payload);
                } else if (offeredMap != null && supportedEncodings.contains(normalizeEncoding(offeredMap))) {
                    acceptedAudio.add(payload);
                }
            }
        }

        if (acceptedAudio.isEmpty()) {
            return List.of();
        }
        acceptedAudio.addAll(acceptedEvents);
        return acceptedAudio;
    }

    private static Set<String> buildSupportedEncodings(List<String> supportedPts, Map<String, String> rtpMaps) {
        Set<String> encodings = new LinkedHashSet<>();
        for (String pt : supportedPts) {
            String map = rtpMaps.get(pt);
            if (map != null) {
                encodings.add(normalizeEncoding(map));
            }
        }
        return encodings;
    }

    private static String normalizeEncoding(String rtpMapValue) {
        String lower = rtpMapValue.trim().toLowerCase(Locale.ROOT);
        // Treat "pcmu/8000/1" identically to "pcmu/8000" per RFC 4566 §6 (default 1 channel)
        if (lower.endsWith("/1")) {
            return lower.substring(0, lower.length() - 2);
        }
        return lower;
    }

    private static int parsePayloadNumber(String pt) {
        try {
            return Integer.parseInt(pt);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private String resolveAnswerDirection(SdpMessage offer, SdpMessage.MediaDescription offeredAudio) {
        String offerDirection = offeredAudio.getDirectionAttribute();
        if (offerDirection == null) {
            offerDirection = offer.getDirectionAttribute();
        }
        if (offerDirection == null) {
            offerDirection = "sendrecv";
        }

        return switch (offerDirection.toLowerCase(Locale.ROOT)) {
            case "sendonly" -> "recvonly";
            case "recvonly" -> "sendonly";
            case "inactive" -> "inactive";
            default -> "sendrecv";
        };
    }

    private Map<String, String> parseRtpMaps(List<String> attributes) {
        Map<String, String> result = new LinkedHashMap<>();
        if (attributes == null) {
            return result;
        }
        for (String attr : attributes) {
            if (attr == null || attr.isBlank()) {
                continue;
            }
            String lower = attr.toLowerCase(Locale.ROOT);
            if (DIRECTION_ATTRIBUTES.contains(lower)) {
                continue;
            }
            if (!lower.startsWith("rtpmap:")) {
                continue;
            }
            int space = attr.indexOf(' ');
            if (space <= "rtpmap:".length()) {
                continue;
            }
            String pt = attr.substring("rtpmap:".length(), space).trim();
            String mapping = attr.substring(space + 1).trim();
            if (!pt.isEmpty() && !mapping.isEmpty()) {
                result.put(pt, mapping);
            }
        }
        return result;
    }
}
