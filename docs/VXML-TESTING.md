# VoiceXML Rendered Testing ("Playwright for VXML")

The `micronaut-vxml-test` module provides a Playwright-style testing harness for **rendered VoiceXML 2.1 calls**. Instead of testing only static XML parsing or stubbed callbacks, it renders real 8 kHz PCM-16LE audio on a deterministic virtual clock (or over live SIP + RTP), enforces real barge-in cutoff semantics, verifies audio health and perceptual transcripts, and exports a self-contained HTML + stereo WAV trace viewer.

---

## Architecture: Three Fidelity Tiers

| Tier | Entry Point | What It Renders | Speed |
| :--- | :--- | :--- | :--- |
| **1. Headless Audio Engine** | `VxmlCall` + `VirtualVxmlMedia` | In-process `VxmlSession` paced in 20 ms PCM frames on `VirtualClockScheduler` (no UDP sockets, zero `Thread.sleep`) | Milliseconds |
| **2. Wire-Level Softphone** | `SipRtpVxmlCall` | Real SIP `INVITE`/`ACK`/`BYE`, SDP negotiation (`PCMU`/`PCMA`/`telephone-event`), UDP RTP streaming, SIP `INFO` & RFC 4733 DTMF | Real-time |
| **3. Perceptual Audio Verification** | `expectHeard(...)` / `AudioStats` | Feeds captured IVR PCM (in-process or G.711-decoded wire audio) through a pluggable `AsrClient` and DSP checks (clipping, silence) | Depends on ASR |

### Core Seams in `micronaut-vxml`
`VxmlSession` accepts optional `Clock`, `ScheduledExecutorService`, and `VxmlTraceListener` injections (all existing constructors remain 100% backwards-compatible):
- `VxmlTraceEvent` — immutable lifecycle records (`SESSION_START`, `STATE_CHANGE`, `FORM_ENTER`, `FIELD_ENTER`, `PROMPT_PLAY`, `PROMPT_END`, `BARGE_IN`, `DTMF_RECEIVED`, `SPEECH_RECEIVED`, `GRAMMAR_MATCH`, `GRAMMAR_NOMATCH`, `NO_INPUT`, `RECORD_START`, `RECORD_END`, `TRANSITION`, `SESSION_TERMINATED`).
- `VxmlTraceListener` — `@FunctionalInterface` with a zero-overhead `VxmlTraceListener.NOOP` default.

---

## Quick Demo

Run the self-contained Bank IVR demo (barge-in cutoff, non-bargeable prompt blocking, 4-digit PIN entry, voice grammar ASR, `<record>`, audio health check, and trace export):

```bash
./gradlew :micronaut-vxml-test:runDemo
```

This generates a Playwright-style trace bundle in `micronaut-vxml-test/build/vxml-demo-trace/`:
- `trace.html` — self-contained HTML viewer with embedded audio player, dual-channel waveform canvas (Blue = IVR, Green = Caller), and clickable event rows that seek playback to the exact millisecond.
- `call.wav` — 8 kHz 16-bit stereo WAV (Left = IVR outbound, Right = Caller inbound).
- `trace.json` — structured timeline of `VxmlTraceEvent`s and `AudioStats`.

---

### Sample Checked-In Report
View a real generated report directly in the repository:
- **[VXML Demo Test Report & Timeline (`docs/reports/vxml-demo/REPORT.md`)](reports/vxml-demo/REPORT.md)**
- **[Interactive HTML Trace Viewer (`docs/reports/vxml-demo/trace.html`)](reports/vxml-demo/trace.html)**
- **[Stereo Call Recording (`docs/reports/vxml-demo/call.wav`)](reports/vxml-demo/call.wav)**
- **[Raw Trace JSON (`docs/reports/vxml-demo/trace.json`)](reports/vxml-demo/trace.json)**

---

## Usage Examples

### 1. Headless Rendered Call (`VxmlCall`)

Add the test dependency in your Gradle module:
```groovy
testImplementation(project(":micronaut-vxml-test"))
```

Drive prompts, barge-in, virtual timeouts, and recordings deterministically:
```java
VxmlCall.fromXml(vxmlXml)
        .withCallId("menu-bargein")
        .withTts(myTtsClient)            // optional: Piper/MRCP/custom TTS
        .withAsr(myAsrClient)            // optional: IVR speech recognizer
        .withVerifierAsr(myVerifierAsr)  // optional: perceptual expectHeard() verifier
        .dial()
        .expectState(VxmlSession.State.WAITING_FOR_INPUT)
        .bargeInDtmf('1', Duration.ofMillis(120))
        .expectAudioPlaying(false)
        .expectEvent(VxmlTraceEvent.Type.BARGE_IN, e -> Boolean.TRUE.equals(e.attributes().get("allowed")))
        .waitForPromptEnd(Duration.ofSeconds(5))
        .expectHeard("welcome to sales")
        .expectNoClipping()
        .expectVariable("dest", "sales")
        .expectExit()
        .exportTrace(Path.of("build/vxml-traces/menu-bargein"));
```

### 2. Wire-Level SIP + RTP Call (`SipRtpVxmlCall`)

Test a live `VxmlController` (or any external RFC 4240/5552 SIP VoiceXML platform) over real UDP SIP + G.711 RTP:
```java
try (SipRtpVxmlCall call = SipRtpVxmlCall.dial(sipClient, serverAddress, "classpath:vxml/sample_menu.vxml")
        .withCallId("wire-e2e")
        .connect()) {

    call.waitForAudio(Duration.ofSeconds(3))
        .waitForAudioDuration(Duration.ofMillis(80), Duration.ofSeconds(3))
        .expectNoClipping()
        .expectHeard("press 1 for sales", verifierAsr)
        .pressDtmfInfo('1')      // RFC 6086 SIP INFO DTMF
        .pressDtmfRtp('2')       // RFC 4733 telephone-event RTP DTMF
        .exportWav(Path.of("build/vxml-traces/wire-e2e.wav"));
}
```

---

---

## Integrating Real ASR for Utterance Verification

`expectHeard(...)` and `expectHeardFuzzy(...)` accept any `net.pilgrim.vxml.speech.AsrClient`, so you can verify rendered audio (in-process or G.711 wire-decoded) with either your existing MRCP/Mistral stack or any local/cloud Whisper-compatible HTTP server:

### Option A — Reuse `MrcpAsrClient` (Mistral Voxtral / MRCPv2)
`MrcpAsrClient` in `micronaut-mrcp` already implements `AsrClient`:
```java
VxmlCall.fromXml(xml)
        .withTts(mrcpTtsClient)
        .withVerifierAsr(mrcpAsrClient)
        .dial()
        .waitForPromptEnd(Duration.ofSeconds(5))
        .expectHeardFuzzy("Press 1 for Sales or 2 for Support", 0.75);
```

### Option B — Local `whisper.cpp`, `faster-whisper`, Mistral, or OpenAI (`OpenAiCompatibleAsrClient`)
`micronaut-vxml-test` includes a zero-dependency `OpenAiCompatibleAsrClient` (JDK `HttpClient`) that wraps 8 kHz PCM into a WAV multipart upload:
```java
// Local whisper.cpp server (e.g. ./whisper-server -m ggml-base.en.bin --port 8080)
AsrClient asr = OpenAiCompatibleAsrClient.localWhisper(URI.create("http://127.0.0.1:8080/inference"));

// Or Mistral Voxtral / OpenAI Whisper / environment auto-detection
// AsrClient asr = OpenAiCompatibleAsrClient.mistral(System.getenv("MISTRAL_API_KEY"));
// AsrClient asr = OpenAiCompatibleAsrClient.openAi(System.getenv("OPENAI_API_KEY"));
// Optional<OpenAiCompatibleAsrClient> asr = OpenAiCompatibleAsrClient.fromEnvironment();
```

`expectHeardFuzzy(expected, minWordOverlap)` normalizes punctuation, casing, and spoken digit words (`"one"` ↔ `"1"`) so minor ASR transcription variance does not cause flaky tests.

---

## Running the Test Suites

```bash
# Core VXML runtime + virtual clock/trace observability tests
./gradlew :micronaut-vxml:test

# Playwright-style headless, barge-in, perceptual, and trace exporter tests
./gradlew :micronaut-vxml-test:test

# Live SIP + RTP wire-level VXML Playwright integration test
./gradlew :sip-app:test --tests net.pilgrim.netann.VxmlPlaywrightIntegrationTest
```
