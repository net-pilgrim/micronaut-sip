package net.pilgrim.sgw.scp.sip;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import net.pilgrim.sgw.asn1.inap.InapCamelCodec;
import net.pilgrim.sgw.config.SignallingGatewayConfiguration;
import net.pilgrim.sgw.model.TcapComponent;
import net.pilgrim.sgw.model.TcapJsonCodec;
import net.pilgrim.sgw.serialization.TcapSerializer;
import net.pilgrim.sgw.serialization.TcapSerializerRegistry;
import net.pilgrim.sgw.model.TcapMessage;
import net.pilgrim.sip.client.ReactiveSipClient;
import net.pilgrim.sip.model.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.*;

/**
 * TCAP-over-SIP Client for communicating with an external SCP (such as a Seagull simulator).
 */
@Singleton
public class ScpSipClient {

    private static final Logger LOG = LoggerFactory.getLogger(ScpSipClient.class);

    private final ReactiveSipClient sipClient;
    private final TcapSerializerRegistry serializerRegistry;
    private final SignallingGatewayConfiguration config;

    @Inject
    public ScpSipClient(ReactiveSipClient sipClient,
                        TcapSerializerRegistry serializerRegistry,
                        SignallingGatewayConfiguration config) {
        this.sipClient = sipClient;
        this.serializerRegistry = serializerRegistry != null ? serializerRegistry : new TcapSerializerRegistry();
        this.config = config != null ? config : new SignallingGatewayConfiguration();
    }

    public ScpSipClient(ReactiveSipClient sipClient,
                        TcapJsonCodec jsonCodec,
                        SignallingGatewayConfiguration config) {
        this(sipClient, new TcapSerializerRegistry(), config);
    }

    /**
     * Initiates a TCAP dialogue over SIP with the SCP by sending an INVITE carrying InitialDP.
     */
    public Mono<TcapMessage> sendInitialDp(String scpTargetUri,
                                           int serviceKey,
                                           String calledParty,
                                           String callingParty) {
        String callId = "scp-tcap-" + UUID.randomUUID().toString().substring(0, 8);
        String clientOtid = "otid-" + UUID.randomUUID().toString().substring(0, 8);

        // Build clean CAMEL InitialDP component and encode using the active TcapSerializer strategy
        TcapComponent idp = TcapComponent.invoke(1, "initialDP", Map.of(
                "serviceKey", serviceKey,
                "calledPartyNumber", calledParty,
                "callingPartyNumber", callingParty
        ));

        TcapMessage beginMsg = TcapMessage.begin(clientOtid, "cap-gsmSSF-to-gsmSCF-AC", List.of(idp));
        TcapSerializer serializer = serializerRegistry.getDefault();
        byte[] body = serializer.encode(beginMsg);

        String fromTag = "sgw-" + UUID.randomUUID().toString().substring(0, 6);
        SipRequest invite = SipRequest.builder(SipMethod.INVITE, scpTargetUri)
                .from("<sip:sgw@127.0.0.1>;tag=" + fromTag)
                .to("<" + scpTargetUri + ">")
                .callId(callId)
                .contentType(serializer.contentType())
                .body(body)
                .build();

        InetSocketAddress dest = parseTargetAddress(scpTargetUri);
        Duration timeout = Duration.ofMillis(config.getScpTimeoutMs());

        LOG.info("Sending TCAP-over-SIP InitialDP to SCP at {} (Call-ID: {}, OTID: {})", scpTargetUri, callId, clientOtid);

        return sipClient.send(invite, dest, true, timeout)
                .flatMap(response -> {
                    if (response.getStatusCode() != 200) {
                        LOG.warn("SCP rejected InitialDP with SIP status {}: {}", response.getStatusCode(), response.getReasonPhrase());
                        return Mono.error(new IllegalStateException("SCP returned non-200 status: " + response.getStatusCode()));
                    }

                    // Confirm dialogue with ACK
                    sipClient.sendAck(invite, response, dest).subscribe(
                            null,
                            err -> LOG.warn("Failed sending ACK to SCP {}: {}", dest, err.getMessage())
                    );

                    byte[] respBody = response.getBody();
                    if (respBody == null || respBody.length == 0) {
                        LOG.warn("SCP 200 OK missing TCAP body");
                        return Mono.empty();
                    }

                    try {
                        TcapSerializer respSerializer = serializerRegistry.resolveForContentType(response.getContentType(), respBody);
                        TcapMessage continueMsg = respSerializer.decode(respBody);
                        LOG.info("Received SCP response: type={}, dtid={}, components={}",
                                continueMsg.getType(), continueMsg.getDtid(), continueMsg.getComponents().size());
                        return Mono.just(continueMsg);
                    } catch (Exception e) {
                        LOG.error("Failed to decode SCP response payload: {}", e.getMessage(), e);
                        return Mono.error(e);
                    }
                });
    }

    /**
     * Terminates an active dialogue with the SCP via BYE (TC_end).
     */
    public Mono<Void> sendEnd(String scpTargetUri, String callId, String fromTag, String toTag) {
        InetSocketAddress dest = parseTargetAddress(scpTargetUri);
        TcapSerializer serializer = serializerRegistry.getDefault();
        SipRequest bye = SipRequest.builder(SipMethod.BYE, scpTargetUri)
                .from("<sip:sgw@127.0.0.1>;tag=" + fromTag)
                .to("<" + scpTargetUri + ">" + (toTag != null ? ";tag=" + toTag : ""))
                .callId(callId)
                .contentType(serializer.contentType())
                .body(serializer.encode(TcapMessage.end("00000000", Collections.emptyList())))
                .build();

        return sipClient.send(bye, dest)
                .then();
    }

    private InetSocketAddress parseTargetAddress(String targetUri) {
        try {
            URI uri = URI.create(targetUri.startsWith("sip:") ? targetUri.replace("sip:", "http://") : targetUri);
            String host = uri.getHost() != null ? uri.getHost() : "127.0.0.1";
            int port = uri.getPort() != -1 ? uri.getPort() : 5060;
            return new InetSocketAddress(host, port);
        } catch (Exception e) {
            return new InetSocketAddress("127.0.0.1", 5060);
        }
    }
}
