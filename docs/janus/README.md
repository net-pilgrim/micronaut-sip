# Janus Gateway WebRTC Integration

This directory contains documentation, operational guides, and configuration files for integrating the **Janus WebRTC Gateway** with the Micronaut SIP / VoiceXML application.

---

## 📚 Documentation Index

1. [**WebRTC Integration with Janus Gateway**](webrtc-janus-integration.md)
   - Architecture overview (Browser `<--SRTP-->` Janus `<--RTP-->` SIP/VXML).
   - End-to-end call flow sequence diagrams.
   - Building Janus Gateway from source with SIP and WebSocket plugins.
   - Troubleshooting, NAT/TURN traversal, scaling, and production security considerations.

2. [**Janus Gateway + VXML Operational Guide**](JANUS_INTEGRATION.md)
   - Component guide (`JanusVxmlController`, `JanusClient`, `RtpVxmlMedia`).
   - Browser WebRTC client usage flow.
   - Step-by-step service startup and verification.
   - Audio frame sizing and buffer performance tuning.

---

## ⚙️ Configuration Files & Installation

- **Pre-configured configuration files**: Located in [`janus-configs/`](janus-configs/):
  - `janus.jcfg`: Core Janus daemon settings, NAT STUN server configuration, and RTP port range (`20000-40000`).
  - `janus.plugin.sip.jcfg`: SIP plugin configuration registering guest access with the local SIP stack (`127.0.0.1:5060`).
  - `janus.transport.websockets.jcfg`: WebSocket transport listener on port `8188` (and secure WSS on port `8989`).
- **Automated Installer**: Run [`install-janus-configs.sh`](install-janus-configs.sh) to backup existing `/opt/janus/etc/janus/` configurations and install project configs:
  ```bash
  ./docs/janus/install-janus-configs.sh
  ```
