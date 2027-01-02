# SIP Proxy & Registered Microservices Demo (Docker Compose)

This demo runs a **Kamailio SIP Registrar & Edge Proxy** (`sip-proxy`) with 5 dedicated Micronaut SIP feature containers (**`netann`**, **`voiceai`**, **`vxml`**, **`mailbox`**, **`sgw`**) that automatically register their SIP AoRs on startup via `REGISTER` (RFC 3261 §10):

```mermaid
flowchart LR
    Client["SIP Client / UAC<br/>(Linphone / test-*.py)"] -->|SIP UDP/TCP :5080| Proxy["Kamailio Registrar & Proxy<br/>demo-sip-proxy (:5080)"]

    NetAnn["demo-netann (:5060)<br/>AoRs: annc, conf<br/>HTTP :8081 | RTP 40100-40120"] -.->|REGISTER| Proxy
    VoiceAI["demo-voiceai (:5060)<br/>AoRs: ai, mrcp<br/>HTTP :8082 | MRCP :1554"] -.->|REGISTER| Proxy
    VXML["demo-vxml (:5060)<br/>AoRs: vxml, dialog<br/>HTTP/WebRTC :8083"] -.->|REGISTER| Proxy
    Mailbox["demo-mailbox (:5060)<br/>AoRs: mailbox, greeting, manage, portal<br/>HTTP :8084 | Volume /tmp/mailbox"] -.->|REGISTER| Proxy
    SGW["demo-sgw (:5060)<br/>AoRs: sgw, tcap, scp-call, in-service<br/>HTTP :8085"] -.->|REGISTER| Proxy

    Proxy -->|INVITE / in-dialog| NetAnn
    Proxy -->|INVITE / in-dialog| VoiceAI
    Proxy -->|INVITE / in-dialog| VXML
    Proxy -->|INVITE / in-dialog| Mailbox
    Proxy -->|INVITE / INFO / BYE| SGW
    SGW -.->|Optional SCP TCAP/M3UA| Seagull["Seagull SCP<br/>(:5090 SIP / :2905 M3UA)"]
```

All 5 feature containers reuse the single `net-pilgrim/sip-app:0.1.3` image built from [`app/Dockerfile`](app/Dockerfile), gated by per-service `@Requires` environment flags and `SipAutoRegistrar` (`SIP_REGISTRATION_ENABLED=true`).

---

## 1. Quick Start

### Start the Stack

From `demo/`:

```bash
docker compose up -d --build
```

### Verify Containers & SIP Registrations

```bash
# Check container status
docker compose ps

# Inspect live SIP REGISTER bindings stored in Kamailio usrloc
docker compose exec sip-proxy kamcmd ul.dump

# Check per-service Micronaut health endpoints
curl -s http://localhost:8081/health   # netann
curl -s http://localhost:8082/health   # voiceai
curl -s http://localhost:8083/health   # vxml (+ WebRTC UI at http://localhost:8083/webrtc)
curl -s http://localhost:8084/health   # mailbox
curl -s http://localhost:8085/health   # sgw
```

---

## 2. Testing with Linphone

The Kamailio proxy listens on **`0.0.0.0:5080`** (UDP & TCP) to avoid conflicting with local softphones on `5060`.

| Service Container | Dial URI (via Kamailio `:5080`) | Expected Flow |
| :--- | :--- | :--- |
| **NetAnn (`netann`)** | `sip:annc@127.0.0.1:5080;play=tone:440,1000;transport=tcp` | Plays 440 Hz tone over RTP and hangs up (`play=` required per RFC 4240) |
| **VoiceAI (`voiceai`)** | `sip:ai@127.0.0.1:5080;transport=tcp` | MRCPv2 TTS welcome prompt + speech recognition + reply |
| **VoiceXML (`vxml`)** | `sip:vxml@127.0.0.1:5080;voicexml=classpath:vxml/sample_menu.vxml;transport=tcp` | Runs interactive VoiceXML IVR menu (DTMF via SIP INFO or RTP) |
| **Voicemail (`mailbox`)** | `sip:mailbox@127.0.0.1:5080;transport=tcp` or `sip:alice+mailbox@127.0.0.1:5080;transport=tcp` | Plays greeting + beep, records voicemail (`#` save / `*` cancel) |
| **SGW SCP Call (`sgw`)** | `sip:scp-call@127.0.0.1:5080;transport=tcp` | Triggers SCP `InitialDP` -> `302` redirect back to `annc` on `netann` |

You can also register a Linphone SIP account against `127.0.0.1:5080` (Kamailio's `usrloc` registrar accepts user registrations alongside the backend service containers).

---

## 3. Automated Test Scripts

All test scripts default to the Kamailio proxy on **`127.0.0.1:5080`**:

```bash
# 1. RFC 4240 NetAnn announcement (routes -> demo-netann)
python3 demo/test-call.py annc

# 2. VoiceXML IVR dialog (routes -> demo-vxml)
python3 demo/test-call.py vxml

# 3. MRCPv2 VoiceAI assistant (routes -> demo-voiceai)
python3 demo/test-call.py ai
python3 demo/test-mrcp.py --host 127.0.0.1 --port 1554

# 4. Interactive Voicemail Mailbox — Save (#) and Cancel (*) flows (routes -> demo-mailbox)
python3 demo/test-mailbox.py --transport tcp
python3 demo/test-mailbox.py --mailbox-user alice+mailbox --mode save

# 5. Signalling Gateway TCAP-over-SIP (routes -> demo-sgw)
python3 demo/test-sgw.py --transport tcp
python3 demo/test-sgw.py --transport tcp --camel
```

---

## 4. Components & Configuration

- **`docker-compose.yml`**: Runs `sip-proxy` + `netann`, `voiceai`, `vxml`, `mailbox`, `sgw` on an isolated bridge network (`sip-net`), plus optional Seagull SCP simulators (`--profile scp`, `--profile m3ua`).
- **`proxy/kamailio.cfg`**:
  - Loads `usrloc.so` (`db_mode=0`, `use_domain=0`) and `registrar.so` to store `REGISTER` bindings from all backend containers and SIP clients.
  - Uses `enable_double_rr=1` so external TCP clients seamlessly reach internal UDP service containers with RFC 3261 §16.4 loose routing for in-dialog `ACK`/`INFO`/`BYE`.
  - Routes initial requests by `lookup("location")` into `$du` while preserving the caller's original `$ru` (keeping RFC 4240 `;play=...` / `;voicexml=...` parameters and `<owner>+mailbox` user parts intact).
- **`app/Dockerfile`**: Multi-stage build packaging `sip-app-*-all.jar` on Eclipse Temurin 25 JRE with `libsctp1` as non-root UID `10001`.

---

## 5. Signalling Gateway Sequence (TCAP over SIP)

```mermaid
sequenceDiagram
    autonumber
    actor Client as test-sgw.py
    participant Proxy as Kamailio Proxy (:5080)
    participant SGW as demo-sgw (:5060)

    Client->>Proxy: INVITE sip:sgw@... (TC_begin, InitialDP or SRI-for-SM)
    Proxy->>SGW: INVITE sip:sgw@... (via usrloc)
    SGW-->>Proxy: 100 Trying
    Proxy-->>Client: 100 Trying
    SGW->>Proxy: 200 OK (tc_continue, dtid assigned, ApplyCharging / IMSI)
    Proxy->>Client: 200 OK (Record-Route attached)
    Client->>Proxy: ACK sip:sgw@... (Route)
    Proxy->>SGW: ACK sip:sgw@...

    Client->>Proxy: INFO sip:sgw@... (tc_continue, playAndCollectUserInfo or PSI)
    Proxy->>SGW: INFO (Loose routed)
    SGW->>Proxy: 200 OK (tc_continue, digitsResponse="1234#" or locationInfo)
    Proxy->>Client: 200 OK

    Client->>Proxy: BYE sip:sgw@... (tc_end)
    Proxy->>SGW: BYE (Loose routed)
    SGW->>Proxy: 200 OK (tc_end)
    Proxy->>Client: 200 OK
```

---

## 6. VoiceXML Voicemail Sequence (Save `#` vs Cancel `*`)

```mermaid
sequenceDiagram
    autonumber
    actor Caller as SIP Client (Linphone / test-mailbox.py)
    participant Proxy as Kamailio Proxy (:5080)
    participant Mailbox as demo-mailbox (:5060)
    participant Vxml as VoiceXML Interpreter
    participant Storage as Object Storage

    Caller->>Proxy: INVITE sip:mailbox@127.0.0.1:5080 (SDP offer)
    Proxy->>Mailbox: INVITE sip:mailbox@... (via usrloc)
    Mailbox->>Proxy: 200 OK (SDP answer with RTP port)
    Proxy->>Caller: 200 OK (SDP answer)
    Caller->>Proxy: ACK (Route)
    Proxy->>Mailbox: ACK

    Note over Mailbox,Vxml: VoiceXML FIA starts form id="mailbox"
    Vxml->>Caller: RTP Outbound: TTS Prompt ("Please leave your message after the tone...")
    Vxml->>Caller: RTP Outbound: Beep (1000 Hz tone, 500 ms)
    Caller->>Mailbox: RTP Inbound: Voice audio packets

    alt User presses '#' (Save message)
        Caller->>Proxy: INFO (Signal=#)
        Proxy->>Mailbox: INFO (Signal=#)
        Mailbox-->>Proxy: 200 OK (X-Received-DTMF: #)
        Proxy-->>Caller: 200 OK
        Vxml->>Caller: RTP Outbound: TTS Prompt ("Thank you, your message has been recorded. Goodbye.")
        Mailbox->>Storage: Store audio recording (caller/timestamp.wav)
    else User presses '*' (Cancel message)
        Caller->>Proxy: INFO (Signal=*)
        Proxy->>Mailbox: INFO (Signal=*)
        Mailbox-->>Proxy: 200 OK (X-Received-DTMF: *)
        Proxy-->>Caller: 200 OK
        Note over Vxml: Branch if msg$.termchar == '*'
        Vxml->>Caller: RTP Outbound: TTS Prompt ("Your message has been cancelled. Goodbye.")
        Note over Mailbox: Audio recording DISCARDED (not stored)
    end

    Mailbox->>Proxy: BYE (VoiceXML exit reached, Route attached)
    Proxy->>Caller: BYE
    Caller->>Proxy: 200 OK
    Proxy->>Mailbox: 200 OK
```

---

## 7. Seagull Simulator SCP Testing (TCAP-over-SIP, M3UA & PlayAnnouncement)

```bash
# Start TCAP-over-SIP SCP simulator (port 5090) with PlayAnnouncement scenario
SGW_SCP_ENABLED=true SGW_SCP_PROTOCOL=SIP SEAGULL_SIP_SCENARIO=scenario-scp-pa-sip.xml \
  docker compose -f demo/docker-compose.yml --profile scp up -d

# Start M3UA SIGTRAN SCP simulator (port 2905)
SGW_SCP_ENABLED=true SGW_SCP_PROTOCOL=M3UA \
  docker compose -f demo/docker-compose.yml --profile m3ua up -d

# Protocol verification (TCAP-over-SIP and M3UA)
python3 demo/test-scp.py --mode sip --scp-port 5090
python3 demo/test-scp.py --mode m3ua --m3ua-port 2905

# End-to-end SCP PlayAnnouncement call (sgw 302 -> sip-proxy -> netann RTP playback)
python3 demo/test-scp-call.py --transport tcp
```
