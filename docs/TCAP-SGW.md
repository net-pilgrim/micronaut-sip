# Signalling Gateway (SGW) - TCAP over SIP

The **Dummy Signalling Gateway (SGW)** simulates telecom SS7/SIGTRAN TCAP (Transaction Capabilities Application Part - ITU-T Q.771-Q.775) transaction dialogues carried over standard SIP (RFC 3261 / RFC 6086) sessions. 

It provides JSON and ASN.1 BER (ITU-T X.690) payload encoding for both **GSM MAP** and **CAMEL / INAP** (3GPP TS 29.078 / ITU-T Q.1218) operations.

---

## 1. Protocol Architecture & SIP Mapping

TCAP dialogue primitives are mapped onto SIP messages exchanged with `sip:sgw@...` or `sip:tcap@...`:

| TCAP Transaction Primitive | SIP Message Mapping | Content-Type | Direction | Description |
|---|---|---|---|---|
| **`TC_begin`** | `INVITE` (or `200 OK` for server-initiated) | `application/json` | Client &rarr; SGW | Opens a new dialogue, allocates originating transaction ID (`otid`). |
| **`TC_continue`** | `200 OK` / `INFO` | `application/json` | Bidirectional | Continues dialogue, binds destination transaction ID (`dtid`), exchanges invokes/results. |
| **`TC_end`** | `BYE` (or `200 OK` to BYE) | `application/json` | Bidirectional | Closes dialogue gracefully, releases transaction IDs. |
| **`TC_abort`** | `BYE` / `INFO` / `4xx-6xx` | `application/json` | Bidirectional | Aborts dialogue due to unrecognized transaction ID or protocol error. |
| **`TC_uni`** | `MESSAGE` | `application/json` | Bidirectional | Unidirectional datagram message with no transaction state. |

---

## 2. TCAP Dialogue State Machine

```mermaid
stateDiagram-v2
    [*] --> IDLE
    
    IDLE --> DIALOGUE_INITIATED: INVITE (TC_begin, otid)
    DIALOGUE_INITIATED --> ACTIVE: 200 OK (tc_continue, dtid)
    DIALOGUE_INITIATED --> TERMINATED: 4xx/5xx/6xx or BYE (tc_abort)
    
    ACTIVE --> ACTIVE: INFO (tc_continue) / 200 OK
    ACTIVE --> TERMINATED: BYE (tc_end)
    ACTIVE --> TERMINATED: INFO / BYE (tc_abort)
    
    TERMINATED --> [*]
```

---

## 3. GSM MAP Call Flow

The client sends a `TC_begin` carrying a GSM MAP `sendRoutingInfoForSM` operation in an `INVITE`. The gateway allocates `dtid`, returns IMSI routing information in `200 OK`, handles mid-dialog `provideSubscriberInfo` via `INFO`, and terminates the dialogue via `BYE` (`tc_end`).

```mermaid
sequenceDiagram
    autonumber
    actor Client as SIP Client / MSC
    participant SGW as Signalling Gateway (SGW)

    Note over Client, SGW: 1. Dialogue Initiation (TC_begin)
    Client->>SGW: INVITE sip:sgw@host (TC_begin, otid=client-01, sendRoutingInfoForSM)
    SGW-->>Client: 100 Trying
    SGW->>Client: 200 OK (tc_continue, otid=client-01, dtid=sgw-01, IMSI, MSC)
    Client->>SGW: ACK sip:sgw@host

    Note over Client, SGW: 2. In-Dialog Query (TC_continue)
    Client->>SGW: INFO sip:sgw@host (tc_continue, dtid=sgw-01, provideSubscriberInfo)
    SGW->>Client: 200 OK (tc_continue, dtid=sgw-01, locationInfo, idle)

    Note over Client, SGW: 3. Dialogue Termination (TC_end)
    Client->>SGW: BYE sip:sgw@host (tc_end, dtid=sgw-01)
    SGW->>Client: 200 OK (tc_end, dtid=sgw-01)
```

---

## 4. CAMEL / INAP IVR Call Flow (with ASN.1 BER)

TCAP can carry ASN.1 BER-encoded INAP / CAMEL (3GPP TS 29.078) payloads. In this flow:
1. Client sends `InitialDP` in `INVITE`.
2. SGW instructs SSP to play an announcement (`playAnnouncement`, opcode 47) in `200 OK`.
3. Client prompts user and collects DTMF digits (`playAndCollectUserInfo` / `promptAndCollectUserInformation`, opcode 48) in mid-dialog `INFO`.
4. SGW returns caller entered digits (`digitsResponse: "1234#"`) in `200 OK`.
5. Client closes dialogue with `BYE` (`tc_end`).

```mermaid
sequenceDiagram
    autonumber
    actor SSP as Client / SSP
    participant SGW as Signalling Gateway / SCP

    Note over SSP, SGW: 1. Initial DP with BER Hex
    SSP->>SGW: INVITE sip:sgw@host (TC_begin, initialDP, berHex)
    SGW-->>SSP: 100 Trying
    SGW->>SSP: 200 OK (tc_continue, INVOKE playAnnouncement, berHex)
    SSP->>SGW: ACK sip:sgw@host

    Note over SSP, SGW: 2. Mid-Dialog Prompt & Collect Digits
    SSP->>SGW: INFO sip:sgw@host (tc_continue, INVOKE playAndCollectUserInfo, berHex)
    SGW->>SSP: 200 OK (tc_continue, RESULT digitsResponse="1234#", berHex)

    Note over SSP, SGW: 3. Dialogue Termination
    SSP->>SGW: BYE sip:sgw@host (tc_end)
    SGW->>SSP: 200 OK (tc_end)
```

---

## 5. Server-Initiated Push Flow

When configured, the gateway can push server-initiated requests (e.g. unsolicited MAP routing info or network-triggered inquiries) via in-dialog `INFO`:

```mermaid
sequenceDiagram
    autonumber
    actor Client as SIP Client
    participant SGW as Signalling Gateway (SGW)

    Client->>SGW: INVITE sip:sgw@host (TC_begin, otid=c-1)
    SGW->>Client: 200 OK (tc_continue, dtid=s-1)
    Client->>SGW: ACK sip:sgw@host

    Note over SGW, Client: Server-Initiated In-Dialog Push
    SGW->>Client: INFO sip:client@host (tc_continue, dtid=s-1, INVOKE networkQuery)
    Client->>SGW: 200 OK (tc_continue, RESULT data)

    Client->>SGW: BYE sip:sgw@host (tc_end)
    SGW->>Client: 200 OK (tc_end)
```

---

## 6. Supported Operations & Opcodes

### GSM MAP Operations
- `sendRoutingInfoForSM`: Resolves MSISDN to IMSI and serving MSC/SGSN addresses.
- `provideSubscriberInfo`: Retrieves subscriber state (idle, busy) and Cell ID / Location Area Code (LAC).
- `checkIMEI`: Equipment identity register check (`whiteListed`, `greyListed`, `blackListed`).
- `forwardSM` / `mo-forwardSM` / `mt-forwardSM`: SMS transfer simulation with message reference tracking.
- `anyTimeInterrogation` (`ATI`): Location and coverage queries.

### INAP / CAMEL Operations (ITU-T Q.1218 / 3GPP TS 29.078)
- `initialDP` (`opcode: 0`): Service key, called party BCD number, calling party BCD number.
- `connect` (`opcode: 20`): Destination routing address.
- `releaseCall` (`opcode: 22`): Q.850 cause code release.
- `continue` (`opcode: 31`): Allows call processing to continue.
- `applyCharging` (`opcode: 35`): Max call duration / currency characteristics.
- `playAnnouncement` (`opcode: 47`): Inband announcement playback (`messageId`, `numberOfLoops`, `duration`).
- `promptAndCollectUserInformation` / `playAndCollectUserInfo` (`opcode: 48`): Prompts user and collects DTMF digits (`minDigits`, `maxDigits`, `endOfReplyDigit`, `cancelDigit`).
- `specializedResourceReport` (`opcode: 49`): SRF announcement completion notification.
- `digitsResponse`: Returned user digits (e.g. `"1234#"`).

---

## 7. JSON Payload Format

### `TC_begin` with CAMEL `initialDP`
```json
{
  "type": "TC_begin",
  "otid": "client-tx-001",
  "dialogue": {
    "applicationContext": "cap-gsmSSF-to-gsmSCF-AC"
  },
  "components": [
    {
      "type": "invoke",
      "invokeId": 1,
      "operation": "initialDP",
      "parameters": {
        "serviceKey": 1,
        "calledPartyNumber": "33612345678",
        "callingPartyNumber": "33698765432"
      },
      "berHex": "301e800101820a913361234567f8830a813369876543f2"
    }
  ]
}
```

### `tc_continue` with INAP `playAnnouncement`
```json
{
  "type": "tc_continue",
  "otid": "client-tx-001",
  "dtid": "sgw-tx-001",
  "components": [
    {
      "type": "invoke",
      "invokeId": 2,
      "operation": "playAnnouncement",
      "parameters": {
        "messageId": 101,
        "announcementText": "Welcome to the service",
        "numberOfLoops": 1,
        "duration": 10,
        "requestAnnouncementComplete": true
      },
      "berHex": "302e302580233021811b57656c636f6d6520746f2074686520766f69636520706f7274616c81010182010a8101ff8201ff"
    }
  ]
}
```

### `tc_continue` with `playAndCollectUserInfo`
```json
{
  "type": "tc_continue",
  "otid": "client-tx-001",
  "dtid": "sgw-tx-001",
  "components": [
    {
      "type": "invoke",
      "invokeId": 3,
      "operation": "playAndCollectUserInfo",
      "parameters": {
        "messageId": 201,
        "minDigits": 1,
        "maxDigits": 4,
        "endOfReplyDigit": "#",
        "simulatedDigits": "1234#"
      }
    }
  ]
}
```

---

## 8. Configuration

In `demo/sip-app/src/main/resources/application.properties`:

```properties
# Signalling Gateway (SGW) Configuration
sgw.enabled=true
sgw.default-application-context=dummy-map-v3
sgw.dialogue-ttl-seconds=300
sgw.delivery-mode=BOTH
sgw.serialization-format=FULL_JSON
# Optional proxy host:port for 302 redirects when SGW and NetAnn run in separate containers
# sgw.redirect-target=127.0.0.1:5080
```

---

## 9. Running the Test Client

Use the included test script `demo/test-sgw.py` (defaults to port `5080`, matching both Kamailio proxy and standalone `sip-app`):

```bash
# Test GSM MAP flow (sendRoutingInfoForSM -> provideSubscriberInfo -> BYE)
python3 demo/test-sgw.py

# Test CAMEL / INAP flow with ASN.1 BER (initialDP -> playAndCollectUserInfo -> BYE)
python3 demo/test-sgw.py --camel

# Test over TCP transport through Kamailio proxy
python3 demo/test-sgw.py --port 5080 --transport tcp --camel
```

---

## 10. Seagull Simulator SCP Integration (TCAP over SIP & M3UA SIGTRAN)

The Signalling Gateway supports interworking with an external **Seagull** simulator acting as an **SCP (Service Control Point)** using the container image `ghcr.io/net-pilgrim/seagull:sha-32b08b9`.

### Supported Protocol Modes

1. **TCAP over SIP (`ScpSipClient`)**:
   - The Gateway sends an `INVITE` with JSON / BER `TC_begin` carrying `InitialDP` to Seagull on port `5090`.
   - Seagull responds with `200 OK` carrying `tc_continue` and CAMEL `connect` or `playAnnouncement`.
2. **M3UA / SS7 SIGTRAN (`M3uaClient`)**:
   - RFC 4666 M3UA layer over SCTP (or TCP) on port `2905`.
   - Performs `ASPUP` and `ASPAC` association handshake.
   - Encapsulates ITU-T Q.773 binary ASN.1 BER TCAP dialogues in ITU-T Q.713 SCCP `UDT` (Unitdata) messages.

### Configuration Properties

In `demo/sip-app/src/main/resources/application.properties`:

```properties
# External SCP (Seagull) Settings
sgw.scp-enabled=true
sgw.scp-protocol=SIP         # SIP or M3UA
sgw.scp-target-uri=sip:scp@127.0.0.1:5090
sgw.scp-m3ua-host=127.0.0.1
sgw.scp-m3ua-port=2905
sgw.scp-m3ua-transport=TCP    # TCP or SCTP
sgw.scp-service-key=1
sgw.scp-timeout-ms=3000
```

### Running the Seagull SCP Containers

```bash
# Start TCAP-over-SIP and M3UA Seagull SCP simulators via docker-compose
docker compose -f demo/docker-compose.yml --profile scp --profile m3ua up -d seagull-scp seagull-scp-m3ua

# Run the test verification script
python3 demo/test-scp.py --mode both
```

---

## 11. Voice Call Interworking Driven by SCP PlayAnnouncement (PA)

When a voice caller (SIP phone, softswitch, or test client) dials a service number (`sip:scp-call@...` or `sip:in-service@...`), the Signalling Gateway acts as the **SSP (Service Switching Point)**:
1. Detects an IN trigger and sends an `InitialDP` to the **SCP (Seagull)**.
2. The SCP returns a `PlayAnnouncement` (`pa`, opcode 47) instruction.
3. The Gateway translates the SCP instruction into a SIP `302 Moved Temporarily` pointing to the built-in RFC 4240 NetAnn announcement service (`sip:annc@...;play=classpath:prompts/welcome.wav`).
4. The caller follows the redirect, sends an `INVITE` to `annc`, and receives 20ms G.711 RTP audio streaming the announcement prompt.

### Mermaid Call Flow: SCP-Driven Announcement Call

```mermaid
sequenceDiagram
    autonumber
    actor Caller as SIP Caller / Softphone
    participant SGW as Signalling Gateway / SSP (sip-app)
    participant SCP as Seagull Simulator (SCP)
    participant NetAnn as NetAnn RFC 4240 (AnnouncementController)

    Note over Caller, SGW: 1. Inbound Voice Call Trigger
    Caller->>SGW: INVITE sip:scp-call@gateway (SDP Offer)
    
    Note over SGW, SCP: 2. IN Trigger -> TCAP Dialogue (InitialDP)
    SGW->>SCP: TC_begin [InitialDP (serviceKey=1, called=scp-call, calling=caller)]
    Note over SCP: Seagull matches scenario<br/>executes CAMEL service logic
    SCP-->>SGW: TC_continue [PlayAnnouncement (msgId=101, text="Welcome...")]

    Note over SGW, Caller: 3. Gateway drives call to Announcement
    SGW->>Caller: 302 Moved Temporarily<br/>Contact: sip:annc@gateway:port#59;play=classpath:prompts/welcome.wav<br/>X-SCP-Action: PlayAnnouncement
    Caller->>SGW: ACK sip:scp-call@gateway

    Note over Caller, NetAnn: 4. Caller connects to NetAnn Announcement
    Caller->>NetAnn: INVITE sip:annc@gateway:port#59;play=classpath:prompts/welcome.wav (SDP Offer)
    NetAnn-->>Caller: 100 Trying
    NetAnn->>Caller: 200 OK (SDP Answer: audio 40000 RTP/AVP 0)
    Caller->>NetAnn: ACK sip:annc@gateway:port

    Note over NetAnn, Caller: 5. Live Audio Streaming over RTP
    loop RTP Audio Streaming (20ms frames)
        NetAnn-->>Caller: RTP Packets (G.711 PCMU / welcome.wav)
    end

    Note over Caller, NetAnn: 6. Call Teardown
    Caller->>NetAnn: BYE sip:annc@gateway:port
    NetAnn-->>Caller: 200 OK
```

### Running the Example SCP-Driven Call Demo

```bash
# Run the end-to-end example call
python3 demo/test-scp-call.py

# Run over TCP transport
python3 demo/test-scp-call.py --transport tcp
```

---

## Pluggable TCAP Serialization Strategies

TCAP-over-SIP payloads support three pluggable `TcapSerializer` strategies (`net.pilgrim.sgw.serialization`), selectable via configuration (`sgw.serialization-format`) and negotiated dynamically per SIP request via `Content-Type` and `Accept` headers:

| Strategy (`sgw.serialization-format`) | Class | SIP `Content-Type` | Wire Format |
| :--- | :--- | :--- | :--- |
| `full-json` *(default)* | `FullJsonTcapSerializer` | `application/json` (also `application/tcap+json`) | Pure JSON TCAP envelope + JSON `parameters` (no binary BER fields) |
| `json-binary-inap` | `JsonBinaryInapTcapSerializer` | `application/tcap+json;payload=ber` (also `application/vnd.tcap.json-ber`) | JSON TCAP envelope + Base64-encoded ASN.1 BER INAP/CAMEL payload (`berBase64`, no text `parameters`) |
| `full-binary` | `FullBinaryTcapSerializer` | `application/vnd.3gpp.tcap` (also `application/tcap+ber`, `application/ber`) | Pure ITU-T Q.773 ASN.1 BER binary TCAP envelope + binary INAP/CAMEL payloads |

### Configuration
```properties
# Options: full-json (default), json-binary-inap, full-binary
sgw.serialization-format=full-json
```

### Content Negotiation
- **Inbound decoding**: `TcapSerializerRegistry` matches the request's `Content-Type` (with raw-byte sniffing fallback for ITU-T Q.773 tags `0x61`/`0x62`/`0x64`/`0x65`/`0x67` vs JSON `{`).
- **Outbound encoding**: Responses honor the request's `Accept` header first, then mirror the request's `Content-Type`, then fall back to `sgw.serialization-format`.
- **Custom strategies**: Register any Micronaut `@Singleton` implementing `TcapSerializer` and it is automatically discovered by `TcapSerializerRegistry`.
