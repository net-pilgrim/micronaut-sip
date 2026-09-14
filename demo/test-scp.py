#!/usr/bin/env python3
"""
Test client for validating Signalling Gateway & Seagull SCP integration across
TCAP over SIP and M3UA (SS7 SIGTRAN).

Usage:
  python3 demo/test-scp.py --mode sip --scp-host 127.0.0.1 --scp-port 5090
  python3 demo/test-scp.py --mode m3ua --m3ua-host 127.0.0.1 --m3ua-port 2905
"""

import sys
import socket
import argparse
import struct
import json
import uuid


def test_tcap_sip(host, port, called="33612345678", calling="33698765432"):
    print(f"[*] Testing TCAP-over-SIP SCP at {host}:{port}")
    call_id = f"scp-test-{str(uuid.uuid4())[:8]}@127.0.0.1"
    otid = f"otid-{str(uuid.uuid4())[:6]}"

    tc_begin = {
        "type": "TC_begin",
        "otid": otid,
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
                    "calledPartyNumber": called,
                    "callingPartyNumber": calling
                }
            }
        ]
    }
    body = json.dumps(tc_begin, indent=2)

    invite = (
        f"INVITE sip:scp@{host}:{port} SIP/2.0\r\n"
        f"Via: SIP/2.0/UDP 127.0.0.1:5063;branch=z9hG4bK-{uuid.uuid4().hex[:8]}\r\n"
        f"From: <sip:sgw@127.0.0.1>;tag=test-client\r\n"
        f"To: <sip:scp@{host}:{port}>\r\n"
        f"Call-ID: {call_id}\r\n"
        f"CSeq: 1 INVITE\r\n"
        f"Contact: <sip:sgw@127.0.0.1:5063>\r\n"
        f"Content-Type: application/json\r\n"
        f"Content-Length: {len(body)}\r\n\r\n"
        f"{body}"
    )

    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.settimeout(5.0)

    try:
        sock.sendto(invite.encode("utf-8"), (host, port))
        data, _ = sock.recvfrom(65535)
        response_text = data.decode("utf-8", errors="replace")

        first_line = response_text.split("\r\n")[0]
        print(f"[+] Received SIP response: {first_line}")

        if "200 OK" in first_line:
            parts = response_text.split("\r\n\r\n", 1)
            if len(parts) > 1:
                resp_json = json.loads(parts[1])
                print(f"[+] TCAP Response Payload:\n{json.dumps(resp_json, indent=2)}")
                print("[SUCCESS] TCAP-over-SIP test completed successfully.")
            return True
        else:
            print(f"[-] Unexpected response: {response_text}")
            return False
    except Exception as e:
        print(f"[-] TCAP-over-SIP test failed: {e}")
        return False
    finally:
        sock.close()


def test_m3ua(host, port, transport="sctp", called="33612345678", calling="33698765432"):
    print(f"[*] Testing M3UA (SIGTRAN over {transport.upper()}) SCP at {host}:{port}")

    proto = getattr(socket, "IPPROTO_SCTP", 132) if transport.lower() == "sctp" else 0
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM, proto)
    sock.settimeout(5.0)

    try:
        sock.connect((host, port))

        # 1. Send ASPUP (Class 3, Type 1)
        # Header: Version(1), Reserved(0), Class(3), Type(1), Length(8)
        aspup = struct.pack("!BBBB I", 1, 0, 3, 1, 8)
        sock.sendall(aspup)

        header = sock.recv(8)
        v, r, cls, msg_type, length = struct.unpack("!BBBB I", header)
        print(f"[+] Received M3UA: Class={cls}, Type={msg_type}, Length={length}")
        if cls != 3 or msg_type != 4:
            print("[-] Expected ASPUP_ACK (Class 3, Type 4)")
            return False
        print("[+] Handshake: ASPUP_ACK verified")

        # 2. Send ASPAC (Class 4, Type 1, Traffic Mode Override = 1)
        # Param: Tag=0x0011, Length=8, Value=1
        aspac_param = struct.pack("!HH I", 0x0011, 8, 1)
        aspac = struct.pack("!BBBB I", 1, 0, 4, 1, 8 + len(aspac_param)) + aspac_param
        sock.sendall(aspac)

        header = sock.recv(8)
        v, r, cls, msg_type, length = struct.unpack("!BBBB I", header)
        if cls != 4 or msg_type != 3:
            print("[-] Expected ASPAC_ACK (Class 4, Type 3)")
            return False
        if length > 8:
            sock.recv(length - 8)
        print("[+] Handshake: ASPAC_ACK verified (Association ACTIVE)")

        # 3. Send DATA with SCCP UDT + TCAP Begin
        otid_hex = "01020304"
        tcap_begin = bytes.fromhex(f"62194804{otid_hex}6c11a10f020101020100300780010182029133")
        # SCCP UDT: Type=0x09, Class=0x00, Ptr1=3, Ptr2=5, Ptr3=7
        sccp = bytes([0x09, 0x00, 0x03, 0x05, 0x07, 0x02, 0x42, 0x92, 0x02, 0x42, 0x93, len(tcap_begin)]) + tcap_begin
        # Protocol Data: OPC(4), DPC(4), SI(1=0x03), NI(1), MP(1), SLS(1) + SCCP
        proto_data = struct.pack("!II BBBB", 1, 2, 3, 2, 0, 0) + sccp
        # M3UA TLV Tag 0x0210
        param_len = 4 + len(proto_data)
        pad = (4 - (param_len % 4)) % 4
        m3ua_param = struct.pack("!HH", 0x0210, param_len) + proto_data + (b"\x00" * pad)
        m3ua_data = struct.pack("!BBBB I", 1, 0, 1, 1, 8 + len(m3ua_param)) + m3ua_param

        sock.sendall(m3ua_data)
        resp = sock.recv(4096)
        v, r, cls, msg_type, length = struct.unpack("!BBBB I", resp[:8])
        print(f"[+] Received M3UA DATA: Class={cls}, Type={msg_type}, Length={length}")
        body = resp[8:]
        while len(body) < length - 8:
            chunk = sock.recv((length - 8) - len(body))
            if not chunk:
                break
            body += chunk
        print(f"[+] Received M3UA DATA payload ({len(body)} bytes)")
        if bytes.fromhex(f"4904{otid_hex}") not in body:
            print(f"[-] Expected echoed TCAP DTID {otid_hex} in response body")
            return False
        print(f"[+] Verified echoed TCAP DTID={otid_hex}")

        print("[SUCCESS] M3UA SIGTRAN test completed successfully.")
        return True
    except Exception as e:
        print(f"[-] M3UA test failed: {e}")
        return False
    finally:
        sock.close()


def main():
    parser = argparse.ArgumentParser(description="Test TCAP-over-SIP and M3UA integration with Seagull SCP")
    parser.add_argument("--mode", choices=["sip", "m3ua", "both"], default="both", help="Protocol mode to test")
    parser.add_argument("--scp-host", default="127.0.0.1", help="SIP SCP Host")
    parser.add_argument("--scp-port", type=int, default=5090, help="SIP SCP Port")
    parser.add_argument("--m3ua-host", default="127.0.0.1", help="M3UA Host")
    parser.add_argument("--m3ua-port", type=int, default=2905, help="M3UA Port")
    parser.add_argument("--m3ua-transport", choices=["sctp", "tcp"], default="sctp", help="M3UA transport (default: sctp)")

    args = parser.parse_args()

    success = True
    if args.mode in ("sip", "both"):
        success = test_tcap_sip(args.scp_host, args.scp_port) and success
    if args.mode in ("m3ua", "both"):
        success = test_m3ua(args.m3ua_host, args.m3ua_port, transport=args.m3ua_transport) and success

    sys.exit(0 if success else 1)


if __name__ == "__main__":
    main()
