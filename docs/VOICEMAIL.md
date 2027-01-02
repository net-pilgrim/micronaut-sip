# VoiceXML-Driven Voicemail & Answering Machine Service (RFC 5552)

A demo/prototype VoiceXML-driven Voicemail and Answering Machine service built with **VoiceXML 2.1**, **Java 25 Virtual Threads**, **Netty Zero-Copy RTP pipelines**, and **Object Storage**.

> [!WARNING]
> The management portal (`manage`/`portal`/`greeting`) is currently a **demo/prototype**: PIN and caller authentication are not yet enforced, and stored-message inbox playback/deletion is incomplete (tracked in issue #33). Do not expose these endpoints unauthenticated in production.

### Quick Reference

- **Standards**: [RFC 5552 (SIP Interface to VoiceXML Media Services)](https://datatracker.ietf.org/doc/html/rfc5552), [W3C VoiceXML 2.1](https://www.w3.org/TR/voicexml21/), [RFC 3261](https://datatracker.ietf.org/doc/html/rfc3261), [RFC 3550 (RTP)](https://datatracker.ietf.org/doc/html/rfc3550)
- **Application Module**: `:sip-app`
- **Controller**: [`MailboxController`](../demo/sip-app/src/main/java/net/pilgrim/mailbox/controller/MailboxController.java)
- **Session Coordinator**: [`MailboxSession`](../demo/sip-app/src/main/java/net/pilgrim/mailbox/service/MailboxSession.java)
- **VoiceXML Document**: [`voicemail_app.vxml`](../demo/sip-app/src/main/resources/vxml/voicemail_app.vxml)
- **Storage Service**: [`MailboxRecordingService`](../demo/sip-app/src/main/java/net/pilgrim/mailbox/service/MailboxRecordingService.java)
- **Integration Test Suite**: [`MailboxIntegrationTest`](../demo/sip-app/src/test/java/net/pilgrim/mailbox/MailboxIntegrationTest.java)
- **Concurrency Benchmark**: 100 concurrent calls executed in 3.80s (100% success rate)

---

## 1. Architectural Overview

The voicemail architecture decouples telephony signaling, audio streaming, dialog state machines, and persistent object storage:

```mermaid
sequenceDiagram
    autonumber
    participant Caller as Caller / SIP Endpoint
    participant Netty as Netty Transport (:micronaut-sip)
    participant Ctrl as MailboxController (:sip-app)
    participant Vxml as VoiceXML Engine (:micronaut-vxml)
    participant RTP as RtpMediaSession (:micronaut-rtp)
    participant Storage as Object Storage (S3 / Local)

    Caller->>Netty: INVITE sip:alice+mailbox@example.com (SDP Offer)
    Netty->>Ctrl: Dispatch on Virtual Thread (@OnInvite)
    Ctrl->>RTP: Allocate media port & create session
    Ctrl->>Netty: 200 OK (SDP Answer)
    Netty-->>Caller: 200 OK
    Caller->>Netty: ACK
    Netty->>Ctrl: Route ACK (Dialog CONFIRMED)
    Ctrl->>Vxml: Start VxmlSession (voicemail_app.vxml)
    
    rect rgb(240, 248, 255)
    note over Vxml,RTP: Greeting & Beep Phase
    Vxml->>RTP: Stream greeting prompt (prov://alice/greeting.wav)
    RTP-->>Caller: RTP Audio Packets (G.711)
    Vxml->>RTP: Stream tone:beep (1000 Hz, 500 ms)
    RTP-->>Caller: RTP Beep Tone
    end

    rect rgb(255, 250, 240)
    note over Caller,Vxml: Voicemail Recording Phase (VXML record)
    Vxml->>RTP: Start recording incoming audio
    Caller-->>RTP: RTP Voice Packets (G.711 u-law)
    Caller->>Netty: SIP INFO (DTMF '#') or inband DTMF
    Netty->>Vxml: Dispatch DTMF event
    Vxml->>RTP: Stop recording & capture PCM buffer
    end

    rect rgb(240, 255, 240)
    note over Ctrl,Storage: Persistence & Teardown
    Ctrl->>Storage: Async upload WAV (alice/caller/timestamp.wav) on Virtual Thread
    Ctrl->>Netty: Send in-dialog BYE
    Netty-->>Caller: BYE
    Caller->>Netty: 200 OK (BYE)
    end
```

---

## 2. Key Capabilities

### 2.1 Deposit Mode (Caller Voicemail)
- **Target URI**: `sip:<owner>+mailbox@...` or `sip:mailbox@...`
- **Flow**:
  1. Plays owner greeting from storage (`prov://<owner>/greeting.wav`) or falls back to system prompt.
  2. Plays 1000 Hz beep tone prompt (`tone:beep`).
  3. Enters `<record name="voice_message" beep="false" maxtime="60s" dtmfterm="true">`.
  4. Supports termination via DTMF `#`, barge-in owner login via `*`, or caller hangup (`BYE`).
  5. Validates audio length (minimum 300ms) and uploads to `<owner>/<caller>/<timestamp>.wav`.

### 2.2 Greeting Recording Mode
- **Target URI**: `sip:<owner>+greeting@...`, `sip:<owner>+manage@...` (or DTMF `2` from management portal)
- **Flow**:
  1. Prompts owner to record custom greeting after the tone *(no PIN authentication yet)*.
  2. Records audio terminated with `#`.
  3. Stores audio to `<owner>/greeting.wav` (or resets to default system greeting via DTMF `3`).

### 2.3 Management Portal (Prototype)
- **Target URI**: `sip:manage@...` or `sip:portal@...`
- **Current status**:
  - Presents a VoiceXML main menu (`1` inbox menu, `2` greeting menu, `*` exit) and announces stored message count.
  - Greeting management (listen, record, restore default) is wired to `MailboxSession`.
  - PIN authentication and full per-message inbox playback/deletion are not yet implemented (tracked in issue #33).

---

## 3. High-Concurrency & Zero-Copy Architecture

### 3.1 Pure Non-Blocking State Machine
- **No `latch.await()` or `.block()`**:
  - The [`VxmlSession`](../micronaut-vxml/src/main/java/net/pilgrim/vxml/runtime/VxmlSession.java) interpreter operates as a pure asynchronous state machine (`READY`, `RUNNING`, `PLAYING_PROMPT`, `WAITING_FOR_INPUT`, `RECORDING`, `TERMINATED`).
  - Executable statements evaluate via continuation callbacks: `executeExecutablesAsync(List<VxmlExecutable>, int, Consumer<FlowControl>)`.
  - Prompts transition state to `PLAYING_PROMPT` and resume execution upon playback finish or barge-in interrupt.

### 3.2 Java 25 Virtual Threads
- **Inbound SIP Request Dispatching**:
  - Netty channel handlers (`SipServerHandler`, `SipTcpServerHandler`) hand incoming requests to `VirtualThreads.run(...)`, returning Netty I/O worker threads in microseconds.
- **Persistence & Cloud I/O**:
  - WAV encoding, disk writes, and Object Storage uploads run on virtual threads, allowing blocking network I/O to unmount carrier threads automatically.

### 3.3 Zero-Copy Data Structures
- **SIP Encoding**:
  - `SipEncoder.encode(SipMessage, ByteBuf)` writes directly into Netty's `ByteBuf` using `ByteBufUtil.writeUtf8()`, eliminating `ByteArrayOutputStream` and intermediate string array allocations.
- **RTP Packetization**:
  - `RtpPacket` avoids defensive array clones with non-cloning constructors and `getPayloadDirect()`.
  - `RtpDatagramCodec` encodes directly into Netty buffers.
- **Reusable Audio Frame Buffers**:
  - `RtpAudioPlayer` and `AnnouncementPlayer` use reusable 320-byte frame buffers, eliminating 50 allocations per second per stream.
- **NIO Gathering I/O**:
  - `AudioRecording.saveWav()` writes the WAV header and PCM data to disk using `FileChannel.write(new ByteBuffer[]{header, pcm})` without composite array allocation.

---

## 4. Concurrency Benchmark (100 Concurrent Calls)

The mailbox application was subjected to high-density concurrency verification in [`MailboxIntegrationTest.testHundredConcurrentVoicemailCalls()`](../demo/sip-app/src/test/java/net/pilgrim/mailbox/MailboxIntegrationTest.java#L761-L888):

| Benchmark Metric | Result |
| :--- | :--- |
| **Concurrent Sessions** | **100 calls in parallel** across 10 mailbox owners |
| **Worker Threads** | Java Virtual Threads (`Thread.ofVirtual().name("concurrent-100-", 0)`) |
| **RTP Media Ports** | 100 isolated UDP ports (10000–20000) allocated without collision |
| **Audio Streaming** | 100 callers streaming 400ms of G.711 u-law audio concurrently |
| **In-Dialog Signaling** | 100 SIP INFO DTMF `#` requests successfully processed |
| **Voicemails Persisted** | **100 / 100 voicemails** uploaded and verified in Object Storage |
| **Total Test Duration** | **3.80 seconds** |
| **Failed Calls** | **0 (0.0%)** |
