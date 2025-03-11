package net.pilgrim.sdp;

import net.pilgrim.sip.sdp.SdpMessage;
import net.pilgrim.sip.sdp.SdpNegotiator;
import net.pilgrim.sip.sdp.SdpParser;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class SdpNegotiatorTest {

    private final SdpParser parser = new SdpParser();
    private final SdpNegotiator negotiator = new SdpNegotiator();

    @Test
    void parsesAudioOfferWithDirectionAndFormats() {
        String offer = """
                v=0
                o=Alice 1000 1000 IN IP4 127.0.0.1
                s=Offer
                c=IN IP4 127.0.0.1
                t=0 0
                m=audio 30000 RTP/AVP 0 8
                a=rtpmap:0 PCMU/8000
                a=rtpmap:8 PCMA/8000
                a=sendonly
                """.replace("\n", "\r\n");

        SdpMessage parsed = parser.parse(offer);
        assertEquals("0", parsed.getVersion());
        SdpMessage.MediaDescription audio = parsed.findFirstAudioMedia();
        assertNotNull(audio);
        assertEquals(30000, audio.getPort());
        assertEquals("sendonly", audio.getDirectionAttribute());
        assertEquals(2, audio.getFormats().size());
        assertEquals("0", audio.getFormats().get(0));
        assertEquals("8", audio.getFormats().get(1));
    }

    @Test
    void createsAnswerWithInverseDirectionAndSharedCodec() {
        String offer = """
                v=0
                o=Alice 1000 1000 IN IP4 127.0.0.1
                s=Offer
                c=IN IP4 127.0.0.1
                t=0 0
                m=audio 30000 RTP/AVP 8 0
                a=rtpmap:8 PCMA/8000
                a=rtpmap:0 PCMU/8000
                a=sendonly
                """.replace("\n", "\r\n");

        String answer = negotiator.createAnswer(offer);
        SdpMessage parsedAnswer = parser.parse(answer);
        SdpMessage.MediaDescription audio = parsedAnswer.findFirstAudioMedia();
        assertNotNull(audio);
        assertEquals("recvonly", audio.getDirectionAttribute());
        assertEquals("8", audio.getFormats().get(0));
        assertTrue(answer.contains("a=rtpmap:8 PCMA/8000"));
    }

    @Test
    void createsOfferWithAudioAndDefaultCodec() {
        String offer = negotiator.createOffer();
        SdpMessage parsed = parser.parse(offer);
        SdpMessage.MediaDescription audio = parsed.findFirstAudioMedia();
        assertNotNull(audio);
        assertEquals("audio", audio.getMedia());
        assertTrue(audio.getFormats().contains("0"));
        assertEquals("sendrecv", audio.getDirectionAttribute());
    }

    @Test
    void createsOfferAndAnswerWithCustomDynamicPort() {
        String offer = negotiator.createOffer(10500);
        SdpMessage parsedOffer = parser.parse(offer);
        assertEquals(10500, parsedOffer.findFirstAudioMedia().getPort());

        String answer = negotiator.createAnswer(offer, 10502);
        SdpMessage parsedAnswer = parser.parse(answer);
        assertEquals(10502, parsedAnswer.findFirstAudioMedia().getPort());
    }

    @Test
    void createsOfferAndAnswerWithCustomAdvertisedIpAndIncrementsOriginVersion() {
        String customIp = "198.51.100.25";
        String offer = negotiator.createOffer(10500, customIp);
        SdpMessage parsedOffer = parser.parse(offer);
        assertEquals("IN IP4 198.51.100.25", parsedOffer.getConnection());
        assertTrue(parsedOffer.getOrigin().startsWith("MicronautSIP "));
        assertTrue(parsedOffer.getOrigin().endsWith(" IN IP4 198.51.100.25"));

        String answer = negotiator.createAnswer(offer, 10502, customIp);
        SdpMessage parsedAnswer = parser.parse(answer);
        assertEquals("IN IP4 198.51.100.25", parsedAnswer.getConnection());
        long offerVer = Long.parseLong(parsedOffer.getOrigin().split(" ")[2]);
        long answerVer = Long.parseLong(parsedAnswer.getOrigin().split(" ")[2]);
        assertTrue(answerVer > offerVer, "RFC 3264 §8: origin version must increment on renegotiation");

        // IPv6 uses IN IP6
        String ipv6Offer = negotiator.createOffer(10500, "2001:db8::1");
        assertTrue(ipv6Offer.contains("c=IN IP6 2001:db8::1"));
        assertTrue(ipv6Offer.contains("IN IP6 2001:db8::1"));
    }

    @Test
    void preservesAllMediaLinesAndRejectsNonAudioWithPortZero() {
        String multiStreamOffer = """
                v=0
                o=Caller 1 1 IN IP4 192.0.2.10
                s=MultiStream
                c=IN IP4 192.0.2.10
                t=0 0
                m=audio 40000 RTP/AVP 0 101
                a=rtpmap:0 PCMU/8000
                a=rtpmap:101 telephone-event/8000
                a=fmtp:101 0-16
                a=ptime:20
                m=video 40002 RTP/AVP 96
                a=rtpmap:96 H264/90000
                m=application 40004 UDP/DTLS/SCTP webrtc-datachannel
                """.replace("\n", "\r\n");

        SdpMessage answer = parser.parse(negotiator.createAnswer(multiStreamOffer, 20000));
        assertEquals(3, answer.getMediaDescriptions().size());

        SdpMessage.MediaDescription audio = answer.getMediaDescriptions().get(0);
        assertEquals("audio", audio.getMedia());
        assertEquals(20000, audio.getPort());
        assertEquals(List.of("0", "101"), audio.getFormats());
        assertTrue(audio.getAttributes().contains("fmtp:101 0-16"));
        assertTrue(audio.getAttributes().contains("ptime:20"));

        SdpMessage.MediaDescription video = answer.getMediaDescriptions().get(1);
        assertEquals("video", video.getMedia());
        assertEquals(0, video.getPort());

        SdpMessage.MediaDescription app = answer.getMediaDescriptions().get(2);
        assertEquals("application", app.getMedia());
        assertEquals(0, app.getPort());
    }

    @Test
    void rejectsUnsupportedCodecsPortZeroOffersAndUnsupportedProfiles() {
        String unsupportedCodecOffer = """
                v=0
                o=Caller 1 1 IN IP4 192.0.2.10
                s=NoMatch
                c=IN IP4 192.0.2.10
                t=0 0
                m=audio 40000 RTP/AVP 18
                a=rtpmap:18 G729/8000
                """.replace("\n", "\r\n");

        SdpMessage parsedUnsupported = parser.parse(unsupportedCodecOffer);
        assertEquals(Optional.empty(), negotiator.tryCreateAnswer(parsedUnsupported, 20000, "127.0.0.1"));
        SdpMessage rejectedAnswer = parser.parse(negotiator.createAnswer(parsedUnsupported, 20000));
        assertEquals(0, rejectedAnswer.findFirstAudioMedia().getPort());

        // Port 0 offer must stay port 0 (never resurrected)
        String portZeroOffer = """
                v=0
                o=Caller 1 1 IN IP4 192.0.2.10
                s=Rejected
                c=IN IP4 192.0.2.10
                t=0 0
                m=audio 0 RTP/AVP 0
                """.replace("\n", "\r\n");
        SdpMessage portZeroAnswer = parser.parse(negotiator.createAnswer(portZeroOffer, 20000));
        assertEquals(0, portZeroAnswer.findFirstAudioMedia().getPort());

        // SRTP / WebRTC SAVPF profile rejected when negotiator is plain RTP/AVP
        String savpfOffer = """
                v=0
                o=Caller 1 1 IN IP4 192.0.2.10
                s=WebRTC
                c=IN IP4 192.0.2.10
                t=0 0
                m=audio 40000 UDP/TLS/RTP/SAVPF 0
                a=rtpmap:0 PCMU/8000
                """.replace("\n", "\r\n");
        assertEquals(Optional.empty(), negotiator.tryCreateAnswer(parser.parse(savpfOffer), 20000, "127.0.0.1"));
    }

    @Test
    void matchesDynamicPayloadTypesByRtpMapNotRawNumber() {
        SdpNegotiator opusNegotiator = new SdpNegotiator(
                "127.0.0.1", 49170, "MicronautSIP", "Call", "RTP/AVP",
                List.of("0", "96"),
                Map.of("0", "PCMU/8000", "96", "opus/48000/2")
        );

        // Offer uses PT 111 for opus/48000/2 and PT 96 for unsupported H264
        String dynamicOffer = """
                v=0
                o=Caller 1 1 IN IP4 192.0.2.10
                s=DynamicPT
                c=IN IP4 192.0.2.10
                t=0 0
                m=audio 40000 RTP/AVP 96 111
                a=rtpmap:96 SPEEX/16000
                a=rtpmap:111 opus/48000/2
                a=fmtp:111 minptime=10;useinbandfec=1
                """.replace("\n", "\r\n");

        SdpMessage answer = parser.parse(opusNegotiator.createAnswer(dynamicOffer, 21000));
        SdpMessage.MediaDescription audio = answer.findFirstAudioMedia();
        assertEquals(21000, audio.getPort());
        assertEquals(List.of("111"), audio.getFormats());
        assertTrue(audio.getAttributes().contains("rtpmap:111 opus/48000/2"));
        assertTrue(audio.getAttributes().contains("fmtp:111 minptime=10;useinbandfec=1"));
    }

    @Test
    void parsesPerMediaConnectionPortCountAndRejectsGarbageText() {
        String sdp = """
                v=0
                o=Alice 1 1 IN IP4 192.0.2.1
                s=Session
                c=IN IP4 192.0.2.1
                t=0 0
                m=audio 49170/2 RTP/AVP 0
                c=IN IP4 198.51.100.42
                m=video 51372 RTP/AVP 31
                """.replace("\n", "\r\n");

        SdpMessage parsed = parser.parse(sdp);
        assertEquals("IN IP4 192.0.2.1", parsed.getConnection());
        SdpMessage.MediaDescription audio = parsed.getMediaDescriptions().get(0);
        assertEquals(49170, audio.getPort());
        assertEquals(2, audio.getPortCount());
        assertEquals("IN IP4 198.51.100.42", audio.getConnection());
        assertEquals("IN IP4 198.51.100.42", parsed.getEffectiveConnection(audio));
        assertEquals("IN IP4 192.0.2.1", parsed.getEffectiveConnection(parsed.getMediaDescriptions().get(1)));

        assertThrows(IllegalArgumentException.class, () -> parser.parse("not valid sdp text at all"));
        assertThrows(IllegalArgumentException.class, () -> parser.parse("s=MissingVersion\r\nt=0 0\r\n"));
    }
}
