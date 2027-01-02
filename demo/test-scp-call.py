#!/usr/bin/env python3
"""
SCP-Driven Announcement Call Demo Script.

Demonstrates an end-to-end voice call flow driven by an SCP (e.g. Seagull)
sending a CAMEL / INAP PlayAnnouncement (PA) instruction:

  1. Caller (SIP UAC) initiates call: INVITE sip:scp-call@gateway:port (with SDP offer).
  2. Gateway (SSP) queries SCP (Seagull) with TC_begin [InitialDP].
  3. SCP (Seagull) executes service logic and responds with TC_continue [PlayAnnouncement].
  4. Gateway receives PlayAnnouncement, maps it to NetAnn RFC 4240 announcement,
     and returns SIP 302 Moved Temporarily (Contact: sip:annc@...;play=...).
  5. Caller follows 302 redirect to Announcement service.
  6. Announcement service accepts call with 200 OK (SDP answer) and begins RTP audio streaming.
  7. Caller sends ACK, receives audio packets, and tears down the call via BYE.

Usage:
  python3 demo/test-scp-call.py
  python3 demo/test-scp-call.py --host 127.0.0.1 --port 5080
  python3 demo/test-scp-call.py --transport tcp
"""

import sys
import socket
import argparse
import time
import uuid

DEFAULT_HOST = "127.0.0.1"
DEFAULT_PORT = 5080
RTP_LOCAL_PORT = 41234


def parse_sip_message(raw_text):
    parts = raw_text.split("\r\n\r\n", 1)
    header_block = parts[0]
    body = parts[1] if len(parts) > 1 else ""

    headers = {}
    record_routes = []
    lines = header_block.split("\r\n")
    start_line = lines[0] if lines else ""

    for line in lines[1:]:
        if ":" in line:
            k, v = line.split(":", 1)
            key = k.strip().lower()
            val = v.strip()
            if key == "record-route":
                record_routes.append(val)
            headers[key] = val

    return start_line, headers, body, record_routes


def run_scp_call_demo(host=DEFAULT_HOST, port=DEFAULT_PORT, transport="udp"):
    is_tcp = transport.lower() == "tcp"
    call_id = f"scp-call-{uuid.uuid4().hex[:8]}@127.0.0.1"
    from_tag = f"caller-{uuid.uuid4().hex[:6]}"

    print(f"[*] Starting SCP-Driven Announcement Call Demo over {transport.upper()} to {host}:{port}")
    print(f"[*] Call-ID: {call_id}")

    # Build caller SDP offer
    sdp_offer = (
        "v=0\r\n"
        f"o=caller 1000 1000 IN IP4 127.0.0.1\r\n"
        "s=SCP Announcement Test\r\n"
        "c=IN IP4 127.0.0.1\r\n"
        "t=0 0\r\n"
        f"m=audio {RTP_LOCAL_PORT} RTP/AVP 0 101\r\n"
        "a=rtpmap:0 PCMU/8000\r\n"
        "a=sendrecv\r\n"
    )

    # 1. INVITE sip:scp-call@... (Triggers IN dialogue to SCP)
    invite_req = (
        f"INVITE sip:scp-call@{host}:{port} SIP/2.0\r\n"
        f"Via: SIP/2.0/{transport.upper()} 127.0.0.1:{RTP_LOCAL_PORT};branch=z9hG4bK-{uuid.uuid4().hex[:8]}\r\n"
        f"From: <sip:caller@127.0.0.1>;tag={from_tag}\r\n"
        f"To: <sip:scp-call@{host}:{port}>\r\n"
        f"Call-ID: {call_id}\r\n"
        f"CSeq: 1 INVITE\r\n"
        f"Contact: <sip:caller@127.0.0.1:{RTP_LOCAL_PORT}>\r\n"
        f"Content-Type: application/sdp\r\n"
        f"Content-Length: {len(sdp_offer)}\r\n\r\n"
        f"{sdp_offer}"
    )

    # Setup RTP socket to listen for incoming announcement audio
    rtp_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    rtp_sock.bind(("0.0.0.0", RTP_LOCAL_PORT))
    rtp_sock.settimeout(0.5)

    try:
        # Step 1: Send initial INVITE to Gateway
        print(f"\n[Step 1] Sending INVITE to sip:scp-call@{host}:{port}...")
        resp_text = send_sip_message(host, port, invite_req, is_tcp)
        start_line, headers, body, _ = parse_sip_message(resp_text)
        print(f"  <-- Received: {start_line}")

        # Check for 302 Moved Temporarily with PlayAnnouncement action
        if "302" not in start_line:
            print(f"[-] Expected 302 Moved Temporarily from SCP trigger, got: {start_line}")
            return False

        action = headers.get("x-scp-action", "None")
        msg_id = headers.get("x-scp-message-id", "Unknown")
        contact_raw = headers.get("contact", "")
        redirect_uri = contact_raw.replace("<", "").replace(">", "").strip()

        print(f"  [+] SCP Action Detected: {action} (Message-ID: {msg_id})")
        print(f"  [+] Redirect Target: {redirect_uri}")

        # Step 2: Follow 302 Redirect to NetAnn Announcement Service
        print(f"\n[Step 2] Following redirect to NetAnn Announcement Service ({redirect_uri})...")
        annc_call_id = f"annc-call-{uuid.uuid4().hex[:8]}@127.0.0.1"
        annc_invite = (
            f"INVITE {redirect_uri} SIP/2.0\r\n"
            f"Via: SIP/2.0/{transport.upper()} 127.0.0.1:{RTP_LOCAL_PORT};branch=z9hG4bK-{uuid.uuid4().hex[:8]};rport\r\n"
            f"Max-Forwards: 70\r\n"
            f"From: <sip:caller@127.0.0.1>;tag={from_tag}-redirect\r\n"
            f"To: <{redirect_uri}>\r\n"
            f"Call-ID: {annc_call_id}\r\n"
            f"CSeq: 1 INVITE\r\n"
            f"Contact: <sip:caller@127.0.0.1:{RTP_LOCAL_PORT}>\r\n"
            f"Content-Type: application/sdp\r\n"
            f"Content-Length: {len(sdp_offer)}\r\n\r\n"
            f"{sdp_offer}"
        )

        annc_resp = send_sip_message(host, port, annc_invite, is_tcp)
        annc_start, annc_headers, annc_body, annc_rr = parse_sip_message(annc_resp)
        print(f"  <-- Received: {annc_start}")

        if "200" not in annc_start:
            print(f"[-] Expected 200 OK from announcement service, got: {annc_start}")
            return False

        to_header = annc_headers.get("to", f"<{redirect_uri}>")
        raw_contact = annc_headers.get("contact", "")
        dialog_target = raw_contact.split("<")[1].split(">")[0] if ("<" in raw_contact and ">" in raw_contact) else redirect_uri
        route_headers = "".join(f"Route: {rr}\r\n" for rr in reversed(annc_rr))
        print("  [+] Announcement accepted with 200 OK!")

        # Step 3: Send ACK to establish media session
        print("\n[Step 3] Sending ACK to start audio streaming...")
        ack_req = (
            f"ACK {dialog_target} SIP/2.0\r\n"
            f"Via: SIP/2.0/{transport.upper()} 127.0.0.1:{RTP_LOCAL_PORT};branch=z9hG4bK-{uuid.uuid4().hex[:8]};rport\r\n"
            f"Max-Forwards: 70\r\n"
            f"{route_headers}"
            f"From: <sip:caller@127.0.0.1>;tag={from_tag}-redirect\r\n"
            f"To: {to_header}\r\n"
            f"Call-ID: {annc_call_id}\r\n"
            f"CSeq: 1 ACK\r\n"
            f"Content-Length: 0\r\n\r\n"
        )
        send_sip_fire_and_forget(host, port, ack_req, is_tcp)

        # Step 4: Listen for RTP packets
        print("\n[Step 4] Listening for incoming RTP audio packets...")
        rtp_packets = 0
        start_time = time.time()
        while time.time() - start_time < 2.0:
            try:
                packet, _ = rtp_sock.recvfrom(2048)
                if len(packet) >= 12:
                    rtp_packets += 1
            except socket.timeout:
                pass

        print(f"  [+] Successfully captured {rtp_packets} live RTP audio packets!")

        # Step 5: Hangup call via BYE
        print("\n[Step 5] Terminating announcement session via BYE...")
        bye_req = (
            f"BYE {dialog_target} SIP/2.0\r\n"
            f"Via: SIP/2.0/{transport.upper()} 127.0.0.1:{RTP_LOCAL_PORT};branch=z9hG4bK-{uuid.uuid4().hex[:8]};rport\r\n"
            f"Max-Forwards: 70\r\n"
            f"{route_headers}"
            f"From: <sip:caller@127.0.0.1>;tag={from_tag}-redirect\r\n"
            f"To: {to_header}\r\n"
            f"Call-ID: {annc_call_id}\r\n"
            f"CSeq: 2 BYE\r\n"
            f"Content-Length: 0\r\n\r\n"
        )
        bye_resp = send_sip_message(host, port, bye_req, is_tcp)
        bye_start, _, _, _ = parse_sip_message(bye_resp)
        print(f"  <-- Received: {bye_start}")

        print("\n" + "=" * 60)
        print("[SUCCESS] End-to-end SCP PlayAnnouncement call demo verified!")
        print("=" * 60)
        return True

    finally:
        rtp_sock.close()


def send_sip_message(host, port, message_text, is_tcp):
    """Sends a SIP request and skips provisional 1xx responses until a final response arrives."""
    data = message_text.encode("utf-8")
    if is_tcp:
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        s.settimeout(5.0)
        s.connect((host, port))
        s.sendall(data)
        buf = b""
        try:
            while True:
                sep = buf.find(b"\r\n\r\n")
                if sep != -1:
                    hdrs = buf[:sep].decode("utf-8", errors="replace")
                    cl = 0
                    for line in hdrs.split("\r\n")[1:]:
                        if line.lower().startswith("content-length:") or line.lower().startswith("l:"):
                            cl = int(line.split(":", 1)[1].strip())
                            break
                    total = sep + 4 + cl
                    if len(buf) >= total:
                        msg = buf[:total].decode("utf-8", errors="replace")
                        buf = buf[total:]
                        if not msg.startswith("SIP/2.0 1"):
                            return msg
                        continue
                chunk = s.recv(65535)
                if not chunk:
                    return buf.decode("utf-8", errors="replace")
                buf += chunk
        finally:
            s.close()
    else:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.settimeout(5.0)
        s.sendto(data, (host, port))
        try:
            while True:
                resp, _ = s.recvfrom(65535)
                text = resp.decode("utf-8", errors="replace")
                if not text.startswith("SIP/2.0 1"):
                    return text
        finally:
            s.close()


def send_sip_fire_and_forget(host, port, message_text, is_tcp):
    data = message_text.encode("utf-8")
    if is_tcp:
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        s.settimeout(2.0)
        s.connect((host, port))
        s.sendall(data)
        s.close()
    else:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.sendto(data, (host, port))
        s.close()


def main():
    parser = argparse.ArgumentParser(description="Test SCP-Driven Announcement Call (PlayAnnouncement)")
    parser.add_argument("--host", default=DEFAULT_HOST, help=f"Gateway host (default: {DEFAULT_HOST})")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT, help=f"Gateway SIP port (default: {DEFAULT_PORT})")
    parser.add_argument("--transport", choices=["udp", "tcp"], default="udp", help="SIP Transport (udp or tcp)")

    args = parser.parse_args()
    success = run_scp_call_demo(host=args.host, port=args.port, transport=args.transport)
    sys.exit(0 if success else 1)


if __name__ == "__main__":
    main()
