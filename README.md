# Micronaut Reactive SIP (RFC 3261) Multi-Module Project

A reactive [Micronaut](https://micronaut.io) multi-module Gradle project communicating over the **Session Initiation Protocol (SIP)** (RFC 3261) supporting **UDP**, **TCP**, and **TLS** transports powered by **Netty** and **Project Reactor**.

[![CI](https://github.com/net-pilgrim/micronaut-sip/actions/workflows/ci.yml/badge.svg)](https://github.com/net-pilgrim/micronaut-sip/actions/workflows/ci.yml)
[![License](https://img.shields.io/badge/License-AGPLv3-blue.svg)](LICENSE)
[![Java](https://img.shields.io/badge/Java-25-orange.svg)](https://openjdk.org/projects/jdk/25/)

---

## Micronaut Performance Showcase

The Micronaut SIP application combines a reactive Netty transport with a GraalVM Native Image option. SIPp v3.7 benchmarks under identical conditions show the native executable's reduced startup time and memory footprint while maintaining comparable call throughput:

| Benchmark | JVM (Zulu JDK 25) | GraalVM Native Image | Native advantage |
| :--- | ---: | ---: | :--- |
| Startup time | 453 ms | 13 ms | ~35× faster |
| Initial idle memory (RSS) | ~190 MB | ~47 MB | ~75% lower |
| Average memory under 5-minute load | 269 MB | 92 MB | ~66% lower |
| Average CPU under 5-minute load | 13.0% | 10.5% | ~20% lower |
| Sustained call throughput | 49.95 calls/s | 49.92 calls/s | 15,000 calls; 100% success |

Measured mean call latency was approximately 52 ms for both builds when run with `X-Pickup-Delay: 50` (note: `CallController`'s default pickup delay is `300 ms`), leaving less than 2 ms of SIP stack processing overhead. See [Performance & Benchmarking](docs/PERFORMANCE.md) for full results, test details, and commands.

---

## Key Features

1. **RFC 3261 Compliant Multi-Transport SIP Stack**:
   - Asynchronous UDP transport using Netty `NioDatagramChannel`.
   - Streaming TCP transport using Netty `NioServerSocketChannel` / `NioSocketChannel` with stream frame decoding (`Content-Length` boundary framing per RFC 3261 §18.1.1) and keep-alive ping support (RFC 5626).
   - Secure TLS signaling (`SIP over TLS` / `SIPS` per RFC 3261 §19.1/§26 / RFC 5630) on port 5061 via Netty `SslHandler` supporting PKCS12/JKS keystores and mutual TLS client authentication (`clientAuth=REQUIRE`).
   - RFC 3263 DNS Server Location resolving SIP URIs via NAPTR (`SIPS+D2T`, `SIP+D2T`, `SIP+D2U`) -> SRV (`_sips._tcp`, `_sip._tcp`, `_sip._udp`) -> A/AAAA records with priority and weight balancing.
   - High-throughput parser and encoder handling request lines, status lines, multi-value headers, line folding, compact header aliases (`v`, `f`, `t`, `i`, `m`, `c`, `l`), and body payloads (e.g. SDP).
   - Compliant response generation (RFC 3261 §8.2.6) with automatic propagation of `Via`, `From`, `To` (with tag generation), `Call-ID`, and `CSeq`.
   - Request validation enforcing RFC 3261 §8.1/§8.2: missing mandatory headers yield `400 Bad Request`, unsupported methods yield `405 Method Not Allowed` with dynamic `Allow` header, and unsupported `Require` extensions yield `420 Bad Extension` with `Unsupported` header.
   - Reliable provisional responses (`100rel` / `RSeq`) and provisional response acknowledgement (`PRACK` / `RAck`) support with retransmission and transaction matching (RFC 3262).

2. **NAT Traversal & Symmetric Response Routing (RFC 3581 & RFC 3261 §18.2.1)**:
   - Automatic `Via` header processing and IP spoofing mitigation: inserts `received` parameter when source IP differs from `sent-by` host.
   - RFC 3581 `rport` support: populates client source port and routes responses to symmetric NAT address/port.

3. **Declarative SIP Controller & Filter Annotations (Zero Reflection / GraalVM Native AOT)**:
   - `@SipController`: Marks a class as a SIP controller component processed at compile time via `ExecutableMethodProcessor`.
   - `@SipFilter`: Declares a reactive server filter bean with optional URI patterns, method filtering, and execution order.
   - `@OnInvite`: Handles SIP `INVITE` requests.
   - `@OnBye`: Handles SIP `BYE` requests.
   - `@OnAck`: Handles SIP `ACK` requests.
   - `@OnCancel`: Handles SIP `CANCEL` requests.
   - `@OnRegister`: Handles SIP `REGISTER` requests.
   - `@OnOptions`: Handles SIP `OPTIONS` requests.
   - `@OnMessage`: Handles SIP `MESSAGE` instant messaging (RFC 3428).
   - `@OnInfo`: Handles SIP `INFO` requests for mid-dialog signaling and DTMF relay (RFC 2976 / RFC 6086).
   - `@OnPrack`: Handles SIP `PRACK` provisional response acknowledgements (RFC 3262).
   - `@OnSubscribe`: Handles SIP `SUBSCRIBE` event subscriptions (RFC 6665).
   - `@OnNotify`: Handles SIP `NOTIFY` event notifications (RFC 6665).
   - `@OnRefer`: Handles SIP `REFER` call transfer / event requests (RFC 3515).
   - `@OnUpdate`: Handles SIP `UPDATE` session modifications (RFC 3311).
   - `@OnPublish`: Handles SIP `PUBLISH` event state publications (RFC 3903).
   - `@OnSipMethod`: Generic handler for arbitrary SIP methods.
   - `@SipCallId`: Injects `Call-ID` directly into method parameters.
   - `@SipFrom`: Injects `From` header string or parsed `SipUri`.
   - `@SipTo`: Injects `To` header string or parsed `SipUri`.
   - `@SipParam`: Injects request-URI parameters with default values and type conversion (`String`, `int`, `long`, `boolean`).
   - `@SipHeader`: Injects SIP headers directly into method parameters with primitive type conversion.
   - `@SipBody`: Injects the message body (e.g., SDP or text) as `String` or `byte[]`.
   - `@SipDtmf`: Injects parsed DTMF tones (`DtmfSignal`, `char`, `String`) from `application/dtmf-relay` or `application/dtmf` bodies.

4. **End-to-End Reactive Programming**:
   - Controller methods can return:
     - `Mono<SipResponse>` for asynchronous single responses.
     - `Flux<SipResponse>` / `Publisher<SipResponse>` for streaming multiple responses (e.g., emitting `180 Ringing` followed by `200 OK`).
     - `CompletableFuture<SipResponse>` / `CompletionStage<SipResponse>`.
     - `SipResponse` for immediate synchronous responses.
     - `void` for requests requiring no response (such as `ACK`).

5. **Reactive SIP Client (`ReactiveSipClient`)**:
   - **UDP, TCP & TLS Support (RFC 3261 / RFC 5630)**:
     - `send(request, destination)`: final response (`Mono<SipResponse>`), with transport auto-resolved from SIP metadata (`Request-URI transport` / `sips:` scheme / `Via` / request transport).
     - `sendWithProvisional(request, destination)`: provisional + final responses (`Flux<SipResponse>`), with the same transport auto-resolution.
     - `send(request, destination, SipTransport)`: explicit override when transport must be forced.
   - **RFC 3263 DNS Location Overloads**:
     - `send(request)`: resolves target host and transport automatically via NAPTR -> SRV -> A/AAAA lookups.
     - `sendWithProvisional(request)`: reactive stream with DNS location resolution.
   - `sendRegister(...)`: Sends RFC 3261 §10 `REGISTER` requests; paired with [`SipAutoRegistrar`](micronaut-sip/src/main/java/net/pilgrim/sip/client/SipAutoRegistrar.java) (`sip.registration.enabled=true`) for automatic service AoR registration, periodic refresh, and graceful `Expires: 0` deregistration on shutdown.
   - `sendAck(...)`: Sends an RFC 3261-compliant ACK over UDP, TCP, or TLS (`sendAckTls`), with optional SDP payload support for late-offer/answer call flows.
   - `sendPrack(...)`: Sends an RFC 3262-compliant PRACK acknowledging reliable provisional responses.
   - `sendBye(...)`: Terminates active calls over UDP, TCP, or TLS.
   - `sendOneWay(...)`: Fires one-way SIP requests without waiting for response.

6. **Dialog & Session Management (`SipSessionManager`)**:
   - Tracks call state transitions (`INITIAL` -> `EARLY` -> `CONFIRMED` -> `TERMINATED`).
   - Configurable session TTL (`sip.server.session-ttl-ms`, default 30m) and max session cap (`sip.server.max-sessions`, default 10k) with automatic LRU and expired session eviction.
   - Injects active `SipSession` into controller handler parameters.

7. **RFC 3261 §9.2 CANCEL Transaction Matching & Auto `487 Request Terminated`**:
   - Matches pending in-flight INVITE server transactions by topmost `Via` branch parameter and `Call-ID`.
   - Automatically responds to `CANCEL` with `200 OK`.
   - Automatically aborts the pending `INVITE` reactive pipeline and emits `487 Request Terminated` to the caller.
   - Automatically updates active dialog session state to `TERMINATED`.
   - Returns `481 Call/Transaction Does Not Exist` if no matching transaction is pending or if a final response was already sent.
   - Seamlessly invokes `@OnCancel` controller methods for application-level teardown.

8. **Type-Safe Exception Handling (`@SipError`)**:
   - Declarative exception mapping with nearest-ancestor inheritance hierarchy resolution.
   - Maps uncaught application exceptions to custom SIP responses (e.g., `404 Not Found`, `503 Service Unavailable`).

9. **Observability & Micrometer Metrics (`MicrometerSipMetrics`)**:
   - Out-of-the-box Prometheus metrics export via Micronaut Micrometer:
     - `sip.server.requests` (Counter: tagged by `method`, `transport`)
     - `sip.server.responses` (Counter: tagged by `method`, `status_code`, `status_family`, `transport`)
     - `sip.server.request.duration` (Timer: latency distribution tagged by `method`, `status_family`)
     - `sip.server.rejected` (Counter: tagged by `reason`)
     - `sip.sessions.active` (Gauge: real-time active dialog count)
     - `sip.server.transport.active` (Gauge: UDP and TCP channel state)

10. **Operations & Health Endpoint (`SipServerHealthIndicator`)**:
    - Integrates with Micronaut Management `/health` endpoint reporting `UP`/`DOWN` status, bound UDP and TCP ports, and active sessions count.

11. **DoS Flood Mitigation & `513 Message Too Large` (RFC 3261 §21.5.2)**:
    - Enforces configurable limits on maximum message size (default 64 KB), header count (default 100), and header length (default 8 KB).
    - Automatically rejects oversized requests with `513 Message Too Large`.

12. **Reactive Server Filter Chain (`@SipFilter` / `SipServerFilter`)**:
    - Non-blocking reactive interceptor pipeline for cross-cutting concerns (authentication, rate limiting, request/response header mutation, logging).
    - Declarative filtering via `@SipFilter(methods = ..., patterns = ..., order = ...)` and programmatic `Ordered.getOrder()`.
    - Includes built-in `SipMdcFilter` (propagates Call-ID, CSeq, method, and endpoints into SLF4J MDC) and `SipLoggingFilter` (structured request/response access logging with latency tracking).

13. **Token-Bucket IP Rate Limiting & Overload Protection (RFC 3261 §21.5.4)**:
    - High-throughput, lock-free per-IP token-bucket rate limiter with burst allowance and continuous replenishment.
    - Rejects abusive traffic with `503 Service Unavailable` and RFC 3261 `Retry-After: <seconds>` header.
    - Strict RFC 3261 §17.2.1 compliance: rate-limited `ACK` messages are dropped silently without generating error responses.
    - CIDR subnet and exact IP whitelisting (e.g. `10.0.0.0/8`, `192.168.0.0/16`, `127.0.0.1`, `::1`).
    - Bounded tracking cache with automatic idle entry eviction to prevent memory exhaustion from spoofed DoS sweeps.

14. **Basic SDP Handling Module (`micronaut-sdp`)**:
    - Lightweight SDP parser/model (`SdpParser`, `SdpMessage`) for session-level fields, media lines, and attributes.
    - Offer/answer helper (`SdpNegotiator`) supporting default audio offer generation and direction-aware SDP answer generation.

15. **High-Performance RTP Streaming Module (`micronaut-rtp`)**:
    - RTP packet model/parser (`RtpPacket`) with zero-copy Netty `ByteBuf` and `byte[]` serialization, and stream packetizer (`RtpPacketizer`).
    - Asynchronous Netty UDP transport (`RtpNettyReceiver`, `RtpNettySender`, `RtpDatagramCodec`) powered by dedicated media event loops.
    - High-concurrency media session coordinator (`RtpMediaManager`, `RtpMediaSession`) with dynamic port pair allocation (`MediaPortManager`, RFC 3550 §11) and symmetric RTP latching (RFC 4961).
    - Audio frame interceptors and DSP hooks (`AudioFrameProcessor`, `GoertzelDetector`, `SimpleVad`, `AudioFrame`).
    - Pluggable codec SPI (`RtpCodec`, `RtpCodecRegistry`) with G.711 support (`PCMU`/payload type `0`, `PCMA`/payload type `8`).
    - Standard blocking primitives (`RtpStreamSender`, `RtpStreamReceiver`) retained for lightweight/offline tooling.

16. **VoiceXML 2.0 / 2.1 / 3.0 Dialog Engine (`micronaut-vxml`) & SCXML State Machine (`statemachine-core`)**:
    - Standalone, protocol-neutral library module implementing both the W3C VoiceXML 2.0/2.1 Form Interpretation Algorithm (FIA) and W3C [VoiceXML 3.0](https://www.w3.org/TR/voicexml30/) modular Data-Flow-Presentation (DFP) architecture (`LEGACY`, `BASIC`, and `MAXIMAL` profiles).
    - **VoiceXML 2.0 & 2.1**: XXE-hardened XML parser and strongly-typed AST covering `<vxml>`, `<form>`, `<menu>`, `<field>`, `<block>`, `<record>`, `<prompt>`, `<audio>`, `<choice>`, `<option>`, `<goto>` (`next`/`expr`/`nextitem`/`expritem`), `<if>`/`<elseif>`/`<else>`, `<assign>`, `<var>`, `<property>` (including `recordutterance` + `application.lastresult$`), `<data>` (SSRF-hardened XML DOM fetching), `<foreach>` (in prompts and executable blocks), `<mark>` (`markname`/`marktime` barge-in tracking), dynamic `srcexpr` on `<grammar>`/`<script>`/`<subdialog>`, `<subdialog>`/`<param>`/`<return>`, `<transfer>` (`blind`, `bridge`, `consultation` via `VxmlTransferHandler`), `<disconnect namelist="...">`, `<exit>`, `<clear>`, `<reprompt>`, and hierarchical `<catch>`/`<throw>` event handling.
    - **VoiceXML 3.0 ([TR/voicexml30](https://www.w3.org/TR/voicexml30/))**: `<voicexml version="3.0">` & `<dialog>`, External Grammar Module (`<externalgrammar>` & grammar `weight`), Builtin SSML Module (`<speak>`, `<break>`, `<say-as>`, `<sub>`, `<emphasis>`, `<prosody>`), Media Module (`<media>` with `clipBegin`/`clipEnd`, `repeatCount`, `speed`, `soundLevel` dB gain, `cond`, fallback content, video dispatch, and VCR controls on `VxmlMedia`), Parseq Module (`<par>` 16-bit PCM mixing + concurrent video and `<seq>`), Speaker Identification & Verification (`<speaker>` + `SpeakerVerificationClient`), and DFP State Flow (`<state>`, `<final>`, `<onentry>`, `<onexit>`, `<transition>`, `<send>`, `<cancel>`, `<raise>`).
    - **SCXML 1.0 & Typed State Machine Core Engine (`statemachine-core`)**: Event-driven state machine powering VoiceXML 3.0 DFP flows, CCXML, and standalone Java workflows with `<scxml>`, `<datamodel>`/`<data>`, `<state>`/`<final>`, `<onentry>`/`<onexit>`, `<assign location>`, `<raise>`, `<log>`, eventless transitions, delayed virtual-thread `<send>`/`<cancel>`, FIFO event queue, and enhanced ECMAScript expression evaluator (arrays, indexing, methods, W3C DOM traversal). Also provides a strongly typed fluent Java builder (`TypedStateMachineBuilder` / `TypedStateMachine<S, E, C>` with programmatic `Guard`s) and zero-reflection Micronaut AOT declarative annotations (`@StateMachine`, `@OnTransition`, `@OnEntry`, `@OnExit`, `@Guard`, `AnnotatedStateMachineFactory`, and compile-time `StateMachineTypeElementVisitor`). See [Examples](docs/EXAMPLES.md#example-typed--annotated-state-machines-statemachine-core).
    - DTMF and speech grammar matcher supporting W3C SRGS XML/ABNF grammars, built-in types (`digits`, `boolean`), weights, and choice shortcuts.
    - Abstract speech & biometric layer (`TtsClient`, `AsrClient`, `SpeakerVerificationClient`) with fallback synthetic tone generation (`ToneGenerator`), pluggable audio/protocol loader (`VxmlAudioLoader`), and decoupled `VxmlMedia` interface.

17. **Behavior-Driven Development (BDD/TDD) Validation Module (`micronaut-sip-bdd`)**:
    - Gherkin-based executable specifications running on Cucumber-JVM (`.feature` files).
    - Virtual User Agents (`VirtualUserAgent`) with dynamic UDP Netty ports, RFC 3261 state machines (`EARLY`, `CONFIRMED`, `TERMINATED`), and CSeq transaction tracking.
    - Race-free asynchronous `SipMailbox` with synchronized predicate awaiters and quiet-period assertions.
    - Automatic RFC 2617 / RFC 3261 MD5 Digest Authentication calculation and challenge-response retries.
    - SDP offer/answer inspection and audio codec negotiation assertions via `:micronaut-sdp`.
    - Automated Mermaid sequence diagram generation embedded into test execution logs and Cucumber reports.

18. **Unified SIP Application Module (`sip-app`)**:
    - Complete standalone SIP server application unifying all media and signaling controllers under a modular `@SipController` architecture:
      - [`CallController`](demo/sip-app/src/main/java/net/pilgrim/controller/CallController.java): Two-party conversational setup, confirmation, teardown, cancellation, reliable PRACK, and capability discovery.
      - [`EarlyMediaController`](demo/sip-app/src/main/java/net/pilgrim/controller/EarlyMediaController.java): RFC 3960 early-media ringback audio streaming during provisional 183 Session Progress.
      - [`AnnouncementController`](demo/sip-app/src/main/java/net/pilgrim/netann/controller/AnnouncementController.java): RFC 4240 NetAnn announcement media server (`sip:annc@...`, `sip:conf@...`), Request-URI audio parameters, 20ms RTP streaming, and automatic dialog completion.
      - [`VxmlController`](demo/sip-app/src/main/java/net/pilgrim/netann/controller/VxmlController.java): RFC 4240 §4 Dialog Service & RFC 5552 VoiceXML media server interface (`sip:dialog@...`, `sip:vxml@...`).
      - [`VxmlDisabledController`](demo/sip-app/src/main/java/net/pilgrim/netann/controller/VxmlDisabledController.java): RFC 4240 §2 fallback returning 488 when VoiceXML dialogs are disabled.
      - [`MailboxController`](demo/sip-app/src/main/java/net/pilgrim/mailbox/controller/MailboxController.java): RFC 5552 answering machine and voicemail service (`sip:mailbox@...`, `sip:<owner>+mailbox@...`, `sip:manage@...`, `sip:portal@...`) persisting recordings into Object Storage.
      - [`SlowCallController`](demo/sip-app/src/main/java/net/pilgrim/controller/SlowCallController.java): High-latency callee scenarios verifying non-blocking auto 100 Trying emission.
      - [`RegistrationController`](demo/sip-app/src/main/java/net/pilgrim/controller/RegistrationController.java): RFC 3261 Section 10 SIP endpoint registrations.
      - [`DtmfController`](demo/sip-app/src/main/java/net/pilgrim/controller/DtmfController.java): RFC 3428 instant MESSAGE and RFC 2976 / RFC 6086 INFO DTMF relay signaling.
      - [`MrcpVoiceAssistantController`](demo/sip-app/src/main/java/net/pilgrim/controller/MrcpVoiceAssistantController.java): Interactive VoiceAI assistant (`sip:ai@...`, `sip:mrcp@...`) using MRCPv2 TTS/ASR (`:micronaut-mrcp`).
      - [`WebRtcController`](demo/sip-app/src/main/java/net/pilgrim/webrtc/WebRtcController.java) & [`WebRtcSignalController`](demo/sip-app/src/main/java/net/pilgrim/webrtc/WebRtcSignalController.java): Browser WebRTC-to-VoiceXML bridge (`/webrtc`).
      - [`SignallingGatewayController`](micronaut-sgw/src/main/java/net/pilgrim/sgw/controller/SignallingGatewayController.java) *(from `:micronaut-sgw`, prototype/experimental)*: Telecom Signalling Gateway (SGW) supporting both TCAP over SIP (`sip:sgw@...`, `sip:tcap@...`) and RFC 4666 M3UA (SS7 SIGTRAN). Supports external SCP interworking with the Seagull simulator (`ghcr.io/net-pilgrim/seagull:sha-32b08b9`) or [`demo/sigtran-sim`](demo/sigtran-sim/README.md), voice call interworking driven by SCP `PlayAnnouncement` instructions (`sip:scp-call@...`), and ITU-T Q.773 / Q.713 ASN.1 BER encoding for CAMEL/INAP operations (`InitialDP`, `Connect`, `ApplyCharging`, `PlayAnnouncement`, `PromptAndCollectUserInformation`, `ReleaseCall`).
      - [`MsmlServerController`](micronaut-msml/src/main/java/net/pilgrim/msml/server/MsmlServerController.java) *(from `:micronaut-msml`)*: RFC 5707 Media Server Markup Language (MSML) controller (`sip:msml@...`).
      - [`BaseSipController`](demo/sip-app/src/main/java/net/pilgrim/controller/BaseSipController.java): Shared base class managing transport, advertised IP, and Contact URI construction.
    - Every controller is individually toggleable via `@Requires` properties (`netann.enabled`, `netann.vxml.enabled`, `mailbox.enabled`, `voiceai.enabled`, `sgw.enabled`, `sip.demo.call.enabled`, `msml.enabled`, `webrtc.enabled`), enabling the same container image to run either unified or as dedicated registered microservices (`netann`, `voiceai`, `vxml`, `mailbox`, `sgw`) behind a Kamailio registrar (see [`demo/README.md`](demo/README.md) and [`k8s/README.md`](k8s/README.md)).

19. **Event-Driven Non-Blocking Architecture, Java Virtual Threads & Zero-Copy Pipeline**:
    - **Never Block the Event Loop**: Strictly eliminates thread-blocking operations (`latch.await()`, `.block()`, `Thread.sleep()`) from reactive session lifecycles.
    - **Asynchronous State Machines**: VoiceXML ([`VxmlSession`](micronaut-vxml/src/main/java/net/pilgrim/vxml/runtime/VxmlSession.java)), CCXML ([`CcxmlSession`](micronaut-ccxml/src/main/java/net/pilgrim/ccxml/runtime/CcxmlSession.java)), and media sessions operate as event-driven state machines responding to timers and network events via continuation callbacks.
    - **Java 25 Virtual Threads**: Inbound SIP requests and response routing are dispatched to Virtual Threads ([`VirtualThreads.run()`](micronaut-sip/src/main/java/net/pilgrim/sip/util/VirtualThreads.java)), keeping Netty I/O worker event loops unblocked.
    - **Zero-Copy Netty Data Structures**:
      - Direct `ByteBuf` encoding via [`SipEncoder.encode(SipMessage, ByteBuf)`](micronaut-sip/src/main/java/net/pilgrim/sip/parser/SipEncoder.java) and zero-copy slicing in [`SipStreamFrameDecoder`](micronaut-sip/src/main/java/net/pilgrim/sip/transport/SipStreamFrameDecoder.java) and [`SipParser`](micronaut-sip/src/main/java/net/pilgrim/sip/parser/SipParser.java).
      - Non-cloning [`RtpPacket`](micronaut-rtp/src/main/java/net/pilgrim/sip/rtp/RtpPacket.java) payloads and direct Netty [`RtpDatagramCodec`](micronaut-rtp/src/main/java/net/pilgrim/sip/rtp/transport/RtpDatagramCodec.java) serialization.
      - Per-session reusable 320-byte audio frame buffers in [`RtpAudioPlayer`](micronaut-rtp/src/main/java/net/pilgrim/sip/rtp/media/RtpAudioPlayer.java) and [`AnnouncementPlayer`](demo/sip-app/src/main/java/net/pilgrim/netann/service/AnnouncementPlayer.java) avoiding 50 allocations/sec per stream.
      - NIO gathering writes (`FileChannel.write(new ByteBuffer[]{header, pcm})`) in [`AudioRecording.saveWav()`](micronaut-rtp/src/main/java/net/pilgrim/sip/rtp/media/AudioRecording.java) for zero-copy disk writes.

20. **VoiceXML-Driven Voicemail & Answering Machine Service (RFC 5552, Demo / Experimental)**:
    - VoiceXML-driven Voicemail and Answering Machine service ([`MailboxController`](demo/sip-app/src/main/java/net/pilgrim/mailbox/controller/MailboxController.java)) driven by [`voicemail_app.vxml`](demo/sip-app/src/main/resources/vxml/voicemail_app.vxml) and Object Storage.
    - Personalized greeting recording and playback (`prov://<owner>/greeting.wav`) with automatic fallback to system prompts.
    - Caller voicemail deposit with DTMF termination (`#` save, `*` cancel, or caller hangup/BYE) and multi-tenant persistence (`<owner>/<caller>/<timestamp>.wav`).
    - Prototype owner management menu (greeting recording/reset and basic inbox navigation; PIN authentication and full inbox playback/deletion are not yet implemented).
    - Concurrency benchmark: verified at **100 concurrent deposit calls** in **3.8 seconds** with 100% success rate. See [docs/VOICEMAIL.md](docs/VOICEMAIL.md).

---

## RFC Compliance

See the [RFC compliance matrix](docs/COMPLIANCE.md) for implemented standards and their verification.

---

## Examples & Call Flows

- See [docs/EXAMPLES.md](docs/EXAMPLES.md) for SIP controller and reactive filter examples.
- See [docs/VOICEMAIL.md](docs/VOICEMAIL.md) for VoiceXML Voicemail & Answering Machine architecture, state machines, and 100 concurrent calls benchmark.
- See [docs/MICRONAUT-NETANN.md](docs/MICRONAUT-NETANN.md) for RFC 4240 NetAnn announcement service architecture, parameter specs, and detailed call flows with sequence diagrams.
- See [docs/TCAP-SGW.md](docs/TCAP-SGW.md) for Telecom Signalling Gateway (SGW) architecture simulating TCAP over SIP, ASN.1 BER encoding, and GSM MAP & CAMEL/INAP call flows with Mermaid sequence diagrams.

---

## Docker Compose & Kubernetes Deployments

- See [demo/README.md](demo/README.md) for the Docker Compose demo featuring a **Kamailio SIP Registrar/Proxy** with 5 auto-registering feature containers (`netann`, `voiceai`, `vxml`, `mailbox`, `sgw`) and optional Seagull SCP simulators.
- See [k8s/README.md](k8s/README.md) for both the standalone unified `sip-app` Kubernetes manifests (`k8s/`) and the registered microservice fleet (`k8s/demo/`).

---

## Configuration

Default development configuration in [`demo/sip-app/src/main/resources/application.properties`](demo/sip-app/src/main/resources/application.properties):

```properties
micronaut.application.name=sip-app
sip.server.udp-enabled=true
sip.server.udp.host=0.0.0.0
sip.server.udp.port=5080
sip.server.tcp-enabled=true
sip.server.tcp.host=0.0.0.0
sip.server.tcp.port=5080
sip.server.advertised-ip=127.0.0.1
sip.server.enabled=true
sip.server.server-name=Micronaut-SIP/1.0
sip.server.request-timeout-ms=5000

# RFC 4240 NetAnn Configuration
netann.call.max-active-announcements=2000
netann.call.max-announcements-per-ip=2000

# Mailbox & Object Storage Configuration
micronaut.object-storage.local.default.enabled=true
micronaut.object-storage.local.default.path=build/storage/mailbox
mailbox.enabled=true
mailbox.user=mailbox
mailbox.max-recording-seconds=30
mailbox.finish-dtmf=#

# MRCPv2 & Mistral Audio Configuration
mrcp.server.enabled=true
mrcp.server.port=1554
mistral.audio.default-voice=en_paul_neutral

# RTP Media Port Configuration (expand range for high concurrency, e.g. 10000-20000)
sip.rtp.port-range-start=40000
sip.rtp.port-range-end=40050
```

Additional hardening options (rate limiting, `sip.server.auto-100-trying-delay-ms`, DoS limits, session caps, and Prometheus/health endpoint settings) are shown in [`k8s/sip-app/configmap.yaml`](k8s/sip-app/configmap.yaml).

---

## Gradle Commands

### Build in Dev Container / Containerized JDK 25 Environment
This repository includes a ready-to-use Dev Container manifest at [`.devcontainer/devcontainer.json`](.devcontainer/devcontainer.json) based on `docker.io/library/gradle:jdk25` (OpenJDK 25 + Gradle 9 + persistent Gradle cache volume + SIP/HTTP port forwarding).

You can also run builds directly with `podman` or `docker` without installing JDK 25 locally:
```bash
# Podman (SELinux-safe, keeps host UID ownership)
podman run --rm --userns=keep-id --user 1000:1000 --security-opt label=disable \
  -v "$PWD:/workspace" -v micronaut-sip-gradle-cache:/home/gradle/.gradle -w /workspace \
  docker.io/library/gradle:jdk25 ./gradlew check test --no-daemon

# Docker
docker run --rm -u "$(id -u):$(id -g)" \
  -v "$PWD:/workspace" -v micronaut-sip-gradle-cache:/home/gradle/.gradle -w /workspace \
  docker.io/library/gradle:jdk25 ./gradlew check test --no-daemon
```

### Build & Run All Tests
```bash
./gradlew check test
```

### Run BDD Gherkin Feature Specifications
```bash
./gradlew :micronaut-sip-bdd:test
```

### Run Rendered VoiceXML ("Playwright for VXML") Tests & Demo
```bash
./gradlew :micronaut-vxml-test:test
./gradlew :micronaut-vxml-test:runDemo
```

### Run Consuming Application
```bash
./gradlew :sip-app:run
```

### Build GraalVM Native Executable
```bash
./gradlew :sip-app:nativeCompile
```

### Run Native Executable
```bash
./demo/sip-app/build/native/nativeCompile/sip-app
```

### Publish Libraries to Maven Local
```bash
./gradlew publishToMavenLocal
```
*(Or individually: `./gradlew :statemachine-core:publishToMavenLocal :micronaut-sdp:publishToMavenLocal :micronaut-rtp:publishToMavenLocal :micronaut-sip:publishToMavenLocal :micronaut-mrcp:publishToMavenLocal :micronaut-vxml:publishToMavenLocal :micronaut-msml:publishToMavenLocal :micronaut-sgw:publishToMavenLocal`)*

### Publish Libraries to GitHub Packages
```bash
./gradlew publishAllPublicationsToGitHubPackagesRepository
```
*(Or individually: `./gradlew :statemachine-core:publishAllPublicationsToGitHubPackagesRepository :micronaut-sdp:publishAllPublicationsToGitHubPackagesRepository :micronaut-rtp:publishAllPublicationsToGitHubPackagesRepository :micronaut-sip:publishAllPublicationsToGitHubPackagesRepository :micronaut-mrcp:publishAllPublicationsToGitHubPackagesRepository :micronaut-vxml:publishAllPublicationsToGitHubPackagesRepository :micronaut-msml:publishAllPublicationsToGitHubPackagesRepository :micronaut-sgw:publishAllPublicationsToGitHubPackagesRepository`)*

---

## GitHub Actions CI/CD

The workflow in [`.github/workflows/ci.yml`](.github/workflows/ci.yml) automates:
- **Build & Test**: Checks out code, configures Zulu JDK 25 with Gradle cache, and runs `./gradlew check --continue --info`.
- **Artifact Archiving**: Saves test XML and HTML reports as build artifacts.
- **Publishing**: On pushes to `main`/`master` or new releases, publishes all library modules (`net.pilgrim:statemachine-core`, `net.pilgrim:micronaut-sdp`, `net.pilgrim:micronaut-rtp`, `net.pilgrim:micronaut-sip`, `net.pilgrim:micronaut-mrcp`, `net.pilgrim:micronaut-vxml`, `net.pilgrim:micronaut-msml`, `net.pilgrim:micronaut-sgw`) to GitHub Packages.

---

## Testing

See [docs/TESTING.md](docs/TESTING.md) for automated test suites and protocol conformance testing, and [docs/VXML-TESTING.md](docs/VXML-TESTING.md) for Playwright-style rendered VoiceXML testing (with a [checked-in sample trace report](docs/reports/vxml-demo/REPORT.md)).

---

## Contributing & Security

See [docs/CONTRIBUTING.md](docs/CONTRIBUTING.md) for contribution guidelines and [docs/SECURITY.md](docs/SECURITY.md) for the security policy.

---

## Performance & Benchmarking

See [docs/PERFORMANCE.md](docs/PERFORMANCE.md) for SIPp benchmark results and instructions.
