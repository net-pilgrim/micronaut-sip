package net.pilgrim.sip.bdd.cucumber;

import io.cucumber.datatable.DataTable;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import net.pilgrim.sip.bdd.engine.VirtualUserAgentManager;
import net.pilgrim.sip.bdd.matcher.SipPredicates;
import net.pilgrim.sip.bdd.model.DialogState;
import net.pilgrim.sip.bdd.model.ScenarioContext;
import net.pilgrim.sip.bdd.model.VirtualUserAgent;
import net.pilgrim.sip.model.*;
import net.pilgrim.sip.sdp.SdpMessage;
import net.pilgrim.sip.sdp.SdpParser;
import org.assertj.core.api.Assertions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Cucumber Step Definitions for Gherkin-based SIP verification.
 */
public class SipStepDefinitions {

    private static final Logger LOG = LoggerFactory.getLogger(SipStepDefinitions.class);

    private final ScenarioContext context;
    private final VirtualUserAgentManager agentManager = new VirtualUserAgentManager();
    private final SdpParser sdpParser = new SdpParser();

    public SipStepDefinitions() {
        this.context = ScenarioContext.current();
    }

    public SipStepDefinitions(ScenarioContext context) {
        this.context = context != null ? context : ScenarioContext.current();
    }

    // ==========================================
    // Given Steps
    // ==========================================

    @Given("a SIP endpoint {string}")
    public void givenEndpoint(String actorName) {
        agentManager.createEndpoint(actorName, "127.0.0.1", 0, context);
    }

    @Given("a SIP endpoint {string} at {string}")
    public void givenEndpointAt(String actorName, String uriOrAddress) {
        String interpolated = context.interpolate(uriOrAddress);
        int port = 0;
        String host = "127.0.0.1";

        if (interpolated.startsWith("sip:")) {
            try {
                SipUri uri = SipUri.parse(interpolated);
                if (uri.getPort() > 0) {
                    port = uri.getPort();
                }
                if (uri.getHost() != null) {
                    host = uri.getHost();
                }
            } catch (Exception ignored) {}
        } else if (interpolated.contains(":")) {
            String[] parts = interpolated.split(":");
            host = parts[0];
            port = Integer.parseInt(parts[1]);
        }

        agentManager.createEndpoint(actorName, host, port, context);
    }

    @Given("a SIP endpoint {string} listening on port {int}")
    public void givenEndpointOnPort(String actorName, int port) {
        agentManager.createEndpoint(actorName, "127.0.0.1", port, context);
    }

    @Given("a SIP endpoint {string} with username {string} and password {string}")
    public void givenEndpointWithCredentials(String actorName, String username, String password) {
        VirtualUserAgent agent = context.getActor(actorName);
        if (agent == null) {
            agent = agentManager.createEndpoint(actorName, "127.0.0.1", 0, context);
        }
        agent.setCredentials(username, password);
    }

    @Given("the SIP server under test is at {string}")
    public void givenSutAt(String hostPort) {
        String interpolated = context.interpolate(hostPort);
        String[] parts = interpolated.split(":");
        InetSocketAddress addr = new InetSocketAddress(parts[0], Integer.parseInt(parts[1]));
        context.setSutAddress(addr);
    }

    @Given("the SIP server is running")
    public void givenServerIsRunning() {
        SipServerManager manager = SipServerManager.getInstance();
        if (!manager.isStarted()) {
            manager.startServer();
        }
        context.setSutAddress(manager.getServerAddress());
        LOG.info("SIP server confirmed running at {}", manager.getServerAddress());
    }

    // ==========================================
    // When Steps: Sending Requests & Responses
    // ==========================================

    @When("{string} sends an {string} to {string}")
    public void sendsRequest(String senderName, String methodName, String recipientName) {
        sendsRequestInternal(senderName, methodName, recipientName, null, null);
    }

    @When("{string} sends a {string} to {string}")
    public void sendsRequestA(String senderName, String methodName, String recipientName) {
        sendsRequestInternal(senderName, methodName, recipientName, null, null);
    }

    @When("{string} sends an {string} to {string} with headers:")
    public void sendsRequestWithHeaders(String senderName, String methodName, String recipientName, DataTable dataTable) {
        sendsRequestInternal(senderName, methodName, recipientName, dataTable.asMaps(), null);
    }

    @When("{string} sends a {string} to {string} with headers:")
    public void sendsRequestWithHeadersA(String senderName, String methodName, String recipientName, DataTable dataTable) {
        sendsRequestInternal(senderName, methodName, recipientName, dataTable.asMaps(), null);
    }

    @When("{string} sends an {string} to {string} with body {string}")
    public void sendsRequestWithBody(String senderName, String methodName, String recipientName, String body) {
        sendsRequestInternal(senderName, methodName, recipientName, null, context.interpolate(body));
    }

    @When("{string} sends an {string} to {string} with SDP offer:")
    public void sendsInviteWithSdp(String senderName, String methodName, String recipientName, DataTable dataTable) {
        VirtualUserAgent sender = context.requireActor(senderName);
        String sdp = buildSdpFromTable(dataTable, sender.getBoundAddress().getHostString(), sender.getPort() + 1000);
        sendsRequestInternal(senderName, methodName, recipientName,
                List.of(Map.of("Header-Name", "Content-Type", "Value", "application/sdp")), sdp);
    }

    private void sendsRequestInternal(String senderName, String methodName, String recipientName,
                                      List<Map<String, String>> headers, String body) {
        VirtualUserAgent sender = context.requireActor(senderName);
        VirtualUserAgent recipient = context.getActor(recipientName);

        InetSocketAddress dest;
        String targetUri;

        if (recipient != null) {
            dest = recipient.getBoundAddress();
            targetUri = recipient.getSipUri();
        } else if (context.getSutAddress() != null) {
            dest = context.getSutAddress();
            targetUri = "sip:" + recipientName + "@" + dest.getHostString() + ":" + dest.getPort();
        } else {
            throw new IllegalArgumentException("Unknown recipient or SUT destination: " + recipientName);
        }

        SipMethod method = SipMethod.valueOf(methodName.trim().toUpperCase());

        // For INVITE requests, generate a unique Call-ID per actor to support concurrent calls
        // For CANCEL, copy Call-ID, CSeq number, From, To, and topmost Via from the actor's INVITE (RFC 3261 §9.1)
        SipRequest.Builder builder;
        if (method == SipMethod.CANCEL && sender.getLastSentInvite() != null) {
            SipRequest origInvite = sender.getLastSentInvite();
            builder = SipRequest.builder(SipMethod.CANCEL, origInvite.getUri().toString())
                    .from(origInvite.getFrom())
                    .to(origInvite.getTo())
                    .callId(origInvite.getCallId())
                    .cseq(origInvite.getCSeqNumber(), SipMethod.CANCEL)
                    .contact(sender.getContactHeader());
            if (origInvite.getVia() != null) {
                builder.via(origInvite.getVia());
            }
        } else {
            String callId = (method == SipMethod.INVITE)
                    ? UUID.randomUUID() + "@" + sender.getName() + ".sip-bdd.local"
                    : (sender.getLastCallId() != null ? sender.getLastCallId() : context.getOrCreateCallId());
            builder = SipRequest.builder(method, targetUri)
                    .from("<" + sender.getSipUri() + ">")
                    .to("<" + targetUri + ">")
                    .callId(callId)
                    .contact(sender.getContactHeader());
        }

        if (headers != null) {
            for (Map<String, String> row : headers) {
                String name = row.get("Header-Name");
                if (name == null) name = row.get("header");
                String val = row.get("Value");
                if (val == null) val = row.get("value");
                if (name != null && val != null) {
                    builder.header(name.trim(), context.interpolate(val.trim()));
                }
            }
        }

        if (body != null) {
            builder.body(body);
        }

        SipRequest request = builder.build();
        sender.sendRequest(request, dest, recipientName);
    }

    @When("{string} responds with {string}")
    public void respondsWith(String responderName, String statusStr) {
        respondsWithInternal(responderName, statusStr, null, null);
    }

    @When("{string} responds with {string} with headers:")
    public void respondsWithAndHeaders(String responderName, String statusStr, DataTable dataTable) {
        respondsWithInternal(responderName, statusStr, dataTable.asMaps(), null);
    }

    @When("{string} responds with {string} with SDP answer:")
    public void respondsWithAndSdp(String responderName, String statusStr, DataTable dataTable) {
        VirtualUserAgent responder = context.requireActor(responderName);
        String sdp = buildSdpFromTable(dataTable, responder.getBoundAddress().getHostString(), responder.getPort() + 1000);
        respondsWithInternal(responderName, statusStr,
                List.of(Map.of("Header-Name", "Content-Type", "Value", "application/sdp")), sdp);
    }

    private void respondsWithInternal(String responderName, String statusStr,
                                      List<Map<String, String>> headers, String body) {
        VirtualUserAgent responder = context.requireActor(responderName);
        SipRequest incoming = responder.getLastReceivedRequest() != null
                ? responder.getLastReceivedRequest()
                : (responder.getLastReceivedInvite() != null ? responder.getLastReceivedInvite() : context.getLastRequest());

        if (incoming == null) {
            throw new IllegalStateException("Cannot respond: no received request found on actor '" + responderName + "'");
        }

        int statusCode = SipPredicates.parseStatusCode(statusStr);
        String reason = SipStatus.getReasonPhrase(statusCode);
        SipResponse response = incoming.createResponse(statusCode, reason);

        if (response.getStatusCode() >= 200 && response.getStatusCode() < 300) {
            response.getHeaders().setContact(responder.getContactHeader());
        }

        if (headers != null) {
            for (Map<String, String> row : headers) {
                String name = row.get("Header-Name");
                if (name == null) name = row.get("header");
                String val = row.get("Value");
                if (val == null) val = row.get("value");
                if (name != null && val != null) {
                    response.getHeaders().set(name.trim(), context.interpolate(val.trim()));
                }
            }
        }

        if (body != null) {
            response.setBody(body);
        }

        InetSocketAddress dest = response.getRemoteAddress() != null
                ? response.getRemoteAddress()
                : incoming.getRemoteAddress();

        responder.sendResponse(response, dest, "Peer");
    }

    @When("{string} sends an ACK to {string}")
    public void sendsAck(String senderName, String recipientName) {
        VirtualUserAgent sender = context.requireActor(senderName);
        VirtualUserAgent recipient = context.getActor(recipientName);

        if (recipient != null) {
            sender.sendAck(recipient);
        } else {
            // Sending ACK to SUT - use per-actor state to keep concurrent actors isolated
            SipRequest orig = sender.getLastSentInvite() != null ? sender.getLastSentInvite() : context.getLastRequest();
            SipResponse resp = sender.getLastReceivedResponse() != null
                    ? sender.getLastReceivedResponse()
                    : (context.getLastReceivedMessage() instanceof SipResponse r ? r : null);

            if (orig == null) {
                throw new IllegalStateException("Cannot send ACK: no prior INVITE found");
            }
            if (resp == null) {
                throw new IllegalStateException("Cannot send ACK: no response received");
            }

            InetSocketAddress dest = resp.getRemoteAddress() != null ? resp.getRemoteAddress() : context.getSutAddress();
            String requestUri = resp.getHeaders().get("Contact");
            if (requestUri == null || requestUri.isEmpty()) {
                requestUri = orig.getUri().toString();
            } else {
                // Extract URI from Contact header
                requestUri = requestUri.replaceAll("^.*<(.+)>.*$", "$1");
            }

            SipRequest ack = SipRequest.builder(SipMethod.ACK, requestUri)
                    .from(orig.getFrom())
                    .to(resp.getTo() != null ? resp.getTo() : orig.getTo())
                    .callId(orig.getCallId())
                    .cseq(orig.getCSeqNumber(), SipMethod.ACK)
                    .contact(sender.getContactHeader())
                    .build();

            sender.sendRequest(ack, dest, recipientName);
        }
    }

    @When("{string} sends a BYE to {string}")
    public void sendsBye(String senderName, String recipientName) {
        VirtualUserAgent sender = context.requireActor(senderName);
        VirtualUserAgent recipient = context.getActor(recipientName);

        if (recipient != null) {
            sender.sendBye(recipient);
        } else {
            // Sending BYE to SUT - use per-actor state to keep concurrent actors isolated
            SipRequest orig = sender.getLastSentInvite() != null ? sender.getLastSentInvite() : context.getLastRequest();
            SipResponse resp = sender.getLastReceivedResponse() != null
                    ? sender.getLastReceivedResponse()
                    : (context.getLastReceivedMessage() instanceof SipResponse r ? r : null);

            if (orig == null) {
                throw new IllegalStateException("Cannot send BYE: no active dialog or INVITE found");
            }

            InetSocketAddress dest = resp != null && resp.getRemoteAddress() != null ? resp.getRemoteAddress() : context.getSutAddress();
            String requestUri = resp != null ? resp.getHeaders().get("Contact") : null;
            if (requestUri == null || requestUri.isEmpty()) {
                requestUri = orig.getUri().toString();
            } else {
                // Extract URI from Contact header
                requestUri = requestUri.replaceAll("^.*<(.+)>.*$", "$1");
            }

            // Use the To header from the response if available (will have the remote tag)
            String toHeader = resp != null && resp.getTo() != null ? resp.getTo() : orig.getTo();

            SipRequest bye = SipRequest.builder(SipMethod.BYE, requestUri)
                    .from(orig.getFrom())
                    .to(toHeader)
                    .callId(orig.getCallId())
                    .contact(sender.getContactHeader())
                    .build();

            sender.sendRequest(bye, dest, recipientName);
        }
    }

    @When("{string} sends PRACK acknowledging the provisional response to {string}")
    public void sendsPrack(String senderName, String recipientName) {
        VirtualUserAgent sender = context.requireActor(senderName);
        VirtualUserAgent recipient = context.getActor(recipientName);
        if (recipient != null) {
            sender.sendPrack(recipient);
            return;
        }
        SipRequest orig = sender.getLastSentInvite() != null ? sender.getLastSentInvite() : context.getLastRequest();
        SipResponse prov = sender.getLastReceivedProvisional() != null ? sender.getLastReceivedProvisional() : sender.getLastReceivedResponse();
        if (orig == null || prov == null) {
            throw new IllegalStateException("Cannot send PRACK to SUT: missing original INVITE or provisional response");
        }
        InetSocketAddress dest = prov.getRemoteAddress() != null ? prov.getRemoteAddress() : context.getSutAddress();
        String rseq = prov.getHeaders().get("RSeq");
        if (rseq == null) rseq = "1";
        SipRequest prack = SipRequest.builder(SipMethod.PRACK, orig.getUri().toString())
                .from(orig.getFrom())
                .to(prov.getTo() != null ? prov.getTo() : orig.getTo())
                .callId(orig.getCallId())
                .header("RAck", rseq.trim() + " " + orig.getCSeqNumber() + " " + orig.getMethod().name())
                .contact(sender.getContactHeader())
                .build();
        sender.sendRequest(prack, dest, recipientName);
    }

    @When("{string} retries the last request with valid digest credentials")
    public void retriesWithAuth(String senderName) {
        VirtualUserAgent sender = context.requireActor(senderName);
        SipResponse challenge = context.getLastResponse();
        if (challenge == null) {
            throw new IllegalStateException("No challenge response found in scenario context");
        }

        InetSocketAddress dest = challenge.getRemoteAddress() != null
                ? challenge.getRemoteAddress()
                : context.getSutAddress();

        sender.retryWithAuth(challenge, dest, "SUT");
    }

    // ==========================================
    // Then Steps: Assertions
    // ==========================================

    @Then("{string} receives {string} within {duration}")
    public void receivesStatusWithin(String recipientName, String statusStr, Duration timeout) {
        VirtualUserAgent recipient = context.requireActor(recipientName);
        int statusCode = SipPredicates.parseStatusCode(statusStr);

        SipMessage msg = recipient.getMailbox()
                .awaitMessage(SipPredicates.isResponse(statusCode), timeout)
                .block();

        Assertions.assertThat(msg).isNotNull();
        Assertions.assertThat(msg).isInstanceOf(SipResponse.class);
        context.setLastReceivedMessage(msg);
    }

    @Then("{string} receives an {string} request within {duration}")
    public void receivesRequestWithin(String recipientName, String methodName, Duration timeout) {
        VirtualUserAgent recipient = context.requireActor(recipientName);

        SipMessage msg = recipient.getMailbox()
                .awaitMessage(SipPredicates.isRequest(methodName), timeout)
                .block();

        Assertions.assertThat(msg).isNotNull();
        Assertions.assertThat(msg).isInstanceOf(SipRequest.class);
        context.setLastReceivedMessage(msg);
    }

    @Then("{string} receives a {string} request within {duration}")
    public void receivesRequestWithinA(String recipientName, String methodName, Duration timeout) {
        receivesRequestWithin(recipientName, methodName, timeout);
    }

    @Then("{string} receives no messages within {duration}")
    public void receivesNoMessagesWithin(String recipientName, Duration duration) {
        VirtualUserAgent recipient = context.requireActor(recipientName);
        recipient.getMailbox().assertQuietPeriod(msg -> true, duration).block();
    }

    @Then("header {string} equals {string}")
    public void headerEquals(String headerName, String expectedValue) {
        SipMessage msg = context.getLastReceivedMessage();
        Assertions.assertThat(msg).as("No received message in context").isNotNull();
        String val = msg.getHeaders().get(headerName);
        Assertions.assertThat(val).as("Header %s", headerName).isEqualTo(context.interpolate(expectedValue));
    }

    @Then("header {string} matches regex {string}")
    public void headerMatchesRegex(String headerName, String regex) {
        SipMessage msg = context.getLastReceivedMessage();
        Assertions.assertThat(msg).as("No received message in context").isNotNull();
        String val = msg.getHeaders().get(headerName);
        Assertions.assertThat(val).as("Header %s", headerName).isNotNull();
        Assertions.assertThat(Pattern.compile(regex).matcher(val).find())
                .as("Header '%s' with value '%s' did not match regex '%s'", headerName, val, regex)
                .isTrue();
    }

    @Then("header {string} contains parameter {string} with value {string}")
    public void headerContainsParam(String headerName, String paramName, String paramValue) {
        SipMessage msg = context.getLastReceivedMessage();
        Assertions.assertThat(msg).as("No received message in context").isNotNull();
        String val = msg.getHeaders().get(headerName);
        Assertions.assertThat(val).as("Header %s", headerName).isNotNull();
        String expected = paramName + "=" + context.interpolate(paramValue);
        Assertions.assertThat(val).contains(expected);
    }

    @Then("header {string} contains parameter {string}")
    public void headerContainsParamOnly(String headerName, String paramName) {
        SipMessage msg = context.getLastReceivedMessage();
        Assertions.assertThat(msg).as("No received message in context").isNotNull();
        String val = msg.getHeaders().get(headerName);
        Assertions.assertThat(val).as("Header %s", headerName).isNotNull();
        Assertions.assertThat(val).contains(paramName);
    }

    @Then("the dialog between {string} and {string} is in state {string}")
    public void dialogStateCheck(String actor1Name, String actor2Name, String stateStr) {
        VirtualUserAgent a1 = context.requireActor(actor1Name);
        VirtualUserAgent a2 = context.requireActor(actor2Name);
        DialogState expected = DialogState.valueOf(stateStr.trim().toUpperCase());

        Assertions.assertThat(a1.getDialogState())
                .as("Dialog state of %s", actor1Name)
                .isEqualTo(expected);
        Assertions.assertThat(a2.getDialogState())
                .as("Dialog state of %s", actor2Name)
                .isEqualTo(expected);
    }

    @Then("{string} captures header {string} as {string}")
    public void capturesHeaderAs(String actorName, String headerName, String varName) {
        SipMessage msg = context.getLastReceivedMessage();
        Assertions.assertThat(msg).as("No received message in context").isNotNull();
        String val = msg.getHeaders().get(headerName);
        Assertions.assertThat(val).as("Header %s", headerName).isNotNull();
        context.setVariable(varName, val);
    }

    @Then("SDP negotiated codec is {string}")
    public void sdpNegotiatedCodec(String expectedCodec) {
        SipMessage msg = context.getLastReceivedMessage();
        Assertions.assertThat(msg).as("No received message in context").isNotNull();
        String body = msg.getBodyAsString();
        Assertions.assertThat(body).as("SDP body is null").isNotBlank();

        SdpMessage sdp = sdpParser.parse(body);
        SdpMessage.MediaDescription audio = sdp.findFirstAudioMedia();
        Assertions.assertThat(audio).as("Audio media in SDP").isNotNull();

        boolean matched = audio.getAttributes().stream().anyMatch(a -> a.contains(expectedCodec))
                || audio.getFormats().stream().anyMatch(f -> f.equalsIgnoreCase(expectedCodec));
        Assertions.assertThat(matched)
                .as("SDP attributes '%s' did not contain codec '%s'", audio.getAttributes(), expectedCodec)
                .isTrue();
    }

    // ==========================================
    // Helper Methods
    // ==========================================

    private String buildSdpFromTable(DataTable table, String host, int defaultPort) {
        SdpMessage sdp = new SdpMessage();
        sdp.setOrigin("- 0 0 IN IP4 " + host);
        sdp.setConnection("IN IP4 " + host);

        for (Map<String, String> row : table.asMaps()) {
            String media = row.getOrDefault("media", "audio");
            int port = row.containsKey("port") ? Integer.parseInt(row.get("port")) : defaultPort;
            String proto = row.getOrDefault("proto", "RTP/AVP");
            String codec = row.getOrDefault("codec", "PCMU");

            String formatPayload = "0";
            if (codec.equalsIgnoreCase("PCMA")) formatPayload = "8";
            else if (codec.equalsIgnoreCase("telephone-event")) formatPayload = "101";

            SdpMessage.MediaDescription md = new SdpMessage.MediaDescription(media, port, proto, List.of(formatPayload));
            md.addAttribute("rtpmap:" + formatPayload + " " + codec + "/8000");
            sdp.addMediaDescription(md);
        }

        return sdp.toSdpString();
    }
}
