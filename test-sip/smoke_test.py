#!/usr/bin/env python3
"""End-to-end smoke test for sip_test_server.py over UDP/TCP/TLS, RTP and SRTP."""

import base64
import os
import socket
import ssl
import struct
import sys
import time

sys.path.insert(0, os.path.dirname(__file__))
from sip_test_server import parse_crypto, parse_message  # noqa: E402

try:
    import pylibsrtp
except ImportError:
    pylibsrtp = None

PASSWORD = "testpass"
HOST = "127.0.0.1"


def md5(value):
    import hashlib
    return hashlib.md5(value.encode()).hexdigest()


def recv_exact(sock, length):
    data = b""
    while len(data) < length:
        chunk = sock.recv(length - len(data))
        if not chunk:
            raise ConnectionError("closed")
        data += chunk
    return data


def read_message(stream, tls=False):
    head = b""
    while b"\r\n\r\n" not in head:
        chunk = stream.recv(1)
        if not chunk:
            raise ConnectionError("closed")
        head += chunk
    headers = []
    for line in head.decode().split("\r\n")[1:]:
        if ":" in line:
            name, value = line.split(":", 1)
            headers.append((name.strip(), value.strip()))
    length = 0
    for name, value in headers:
        if name.lower() == "content-length":
            length = int(value or "0")
    body = recv_exact(stream, length) if length else b""
    return parse_message(head + b"\r\n\r\n" + body)


def send_message(stream, message, transport=None, port=None):
    if isinstance(message, str):
        message = message.encode()
    if transport == "UDP" and port is not None:
        stream.sendto(message, (HOST, port))
    else:
        stream.sendall(message)


def digest_params(value):
    value = value.strip()
    scheme, _, rest = value.partition(" ")
    if scheme.lower() in ("digest", "basic"):
        value = rest.strip()
    params = {}
    for part in value.split(","):
        if "=" not in part:
            continue
        key, val = part.split("=", 1)
        val = val.strip()
        if len(val) >= 2 and val[0] == '"' and val[-1] == '"':
            val = val[1:-1]
        params[key.strip().lower()] = val
    return params


def digest_response(method, uri, username, realm, nonce, password, body=b"", qop="auth", cnonce="smoke1", nc="00000001"):
    ha1 = md5(f"{username}:{realm}:{password}")
    ha2 = md5(f"{method}:{uri}")
    if qop == "auth-int":
        ha2 = md5(f"{method}:{uri}:{md5(body.decode())}")
    if qop:
        response = md5(f"{ha1}:{nonce}:{nc}:{cnonce}:{qop}:{ha2}")
    else:
        response = md5(f"{ha1}:{nonce}:{ha2}")
    return (f'Digest username="{username}", realm="{realm}", nonce="{nonce}", '
            f'uri="{uri}", algorithm=MD5, qop="{qop}", nc={nc}, cnonce="{cnonce}", '
            f'response="{response}"')


def connect(transport, port):
    if transport == "UDP":
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.settimeout(5)
        return sock, None
    if transport == "TCP":
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        sock.connect((HOST, port))
        sock.settimeout(5)
        return sock, None
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.check_hostname = False
    context.verify_mode = ssl.CERT_NONE
    raw = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    raw.connect((HOST, port))
    sock = context.wrap_socket(raw, server_hostname=HOST)
    sock.settimeout(5)
    return sock, None


def register(transport, port, username):
    sock, _ = connect(transport, port)
    if transport == "UDP":
        uri = f"sip:1000@{HOST}:{port}"
        request = (f"REGISTER {uri} SIP/2.0\r\n"
                   f"Via: SIP/2.0/{transport} {HOST}:{port};branch=z9hG4bK-reg1\r\n"
                   f"From: <sip:{username}@{HOST}>;tag=caller\r\n"
                   f"To: <sip:{username}@{HOST}>\r\n"
                   f"Call-ID: reg-{username}\r\n"
                   f"CSeq: 1 REGISTER\r\n"
                   f"Contact: <sip:{username}@{HOST}:{port}>\r\n"
                   f"Expires: 300\r\nContent-Length: 0\r\n\r\n")
        sock.sendto(request.encode(), (HOST, port))
        response = parse_message(sock.recv(65535))
        if response.method != "SIP/2.0" or not response.header("WWW-Authenticate"):
            print(f"[{transport}] REGISTER unexpected {response.method}")
            return False
        auth = digest_params(response.header("WWW-Authenticate"))
        nonce, realm = auth["nonce"], auth["realm"]
        request = (f"REGISTER {uri} SIP/2.0\r\n"
                   f"Via: SIP/2.0/{transport} {HOST}:{port};branch=z9hG4bK-reg2\r\n"
                   f"From: <sip:{username}@{HOST}>;tag=caller\r\n"
                   f"To: <sip:{username}@{HOST}>\r\n"
                   f"Call-ID: reg-{username}\r\n"
                   f"CSeq: 2 REGISTER\r\n"
                   f"Authorization: {digest_response('REGISTER', uri, username, realm, nonce, PASSWORD)}\r\n"
                   f"Contact: <sip:{username}@{HOST}:{port}>\r\n"
                   f"Expires: 300\r\nContent-Length: 0\r\n\r\n")
        sock.sendto(request.encode(), (HOST, port))
        response = parse_message(sock.recv(65535))
        ok = response.method == "SIP/2.0" and response.status_code == 200
        print(f"[{transport}] REGISTER -> {response.status_code} {response.reason}")
        sock.close()
        return ok
    stream = sock
    uri = f"sip:1000@{HOST}:{port}"
    request = (f"REGISTER {uri} SIP/2.0\r\n"
               f"Via: SIP/2.0/{transport} {HOST}:{port};branch=z9hG4bK-reg1\r\n"
               f"From: <sip:{username}@{HOST}>;tag=caller\r\n"
               f"To: <sip:{username}@{HOST}>\r\n"
               f"Call-ID: reg-{username}\r\n"
               f"CSeq: 1 REGISTER\r\n"
               f"Contact: <sip:{username}@{HOST}:{port}>\r\n"
               f"Expires: 300\r\nContent-Length: 0\r\n\r\n")
    send_message(stream, request)
    response = read_message(stream)
    if not response.header("WWW-Authenticate"):
        print(f"[{transport}] REGISTER unexpected {response.status_code}")
        return False
    auth = digest_params(response.header("WWW-Authenticate"))
    nonce, realm = auth["nonce"], auth["realm"]
    request = (f"REGISTER {uri} SIP/2.0\r\n"
               f"Via: SIP/2.0/{transport} {HOST}:{port};branch=z9hG4bK-reg2\r\n"
               f"From: <sip:{username}@{HOST}>;tag=caller\r\n"
               f"To: <sip:{username}@{HOST}>\r\n"
               f"Call-ID: reg-{username}\r\n"
               f"CSeq: 2 REGISTER\r\n"
               f"Authorization: {digest_response('REGISTER', uri, username, realm, nonce, PASSWORD)}\r\n"
               f"Contact: <sip:{username}@{HOST}:{port}>\r\n"
               f"Expires: 300\r\nContent-Length: 0\r\n\r\n")
    send_message(stream, request)
    response = read_message(stream)
    ok = response.status_code == 200
    print(f"[{transport}] REGISTER -> {response.status_code} {response.reason}")
    return ok, stream, username


def invite(transport, port, number, srtp, username):
    rtp_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    rtp_sock.bind(("127.0.0.1", 0))
    rtp_port = rtp_sock.getsockname()[1]
    key = os.urandom(16)
    salt = os.urandom(14)
    crypto = ""
    if srtp:
        crypto = (f"a=crypto:1 AES_CM_128_HMAC_SHA1_80 "
                  f"inline:{base64.b64encode(key).decode()}:{base64.b64encode(salt).decode()}")
    crypto_lines = [crypto] if crypto else []
    sdp = "\r\n".join([
        "v=0",
        "o-smoke 1 1 IN IP4 127.0.0.1",
        "s=smoke",
        "c=IN IP4 127.0.0.1",
        "t=0 0",
        f"m=audio {rtp_port} RTP/AVP 0 8",
        "a=rtpmap:0 PCMU/8000",
        *crypto_lines,
        "",
    ])
    call_id = f"inv-{number}-{username}-{int(time.time())}"
    uri = f"sip:{number}@{HOST}:{port}"
    headers = [
        f"Via: SIP/2.0/{transport} {HOST}:{port};branch=z9hG4bK-inv",
        f"From: <sip:{username}@{HOST}>;tag=caller",
        f"To: <sip:{number}@{HOST}>",
        f"Call-ID: {call_id}",
        "CSeq: 1 INVITE",
        f"Contact: <sip:{username}@{HOST}:{port}>",
        f"Content-Type: application/sdp",
        f"Content-Length: {len(sdp.encode())}",
    ]
    # Need auth; do a fresh REGISTER nonce for the INVITE (server accepts any user).
    sock, _ = connect(transport, port)
    stream = sock
    send_message(stream, (f"INVITE {uri} SIP/2.0\r\n" + "\r\n".join(headers) + "\r\n\r\n" + sdp).encode(), transport, port)
    response = None
    while True:
        response = read_message(stream) if transport != "UDP" else parse_message(sock.recv(65535))
        if response.method == "SIP/2.0" and response.status_code != 100:
            break
    if response.status_code == 401:
        auth = digest_params(response.header("WWW-Authenticate"))
        nonce, realm = auth["nonce"], auth["realm"]
        headers[2] = headers[2]  # To unchanged
        headers.insert(4, f"Authorization: {digest_response('INVITE', uri, username, realm, nonce, PASSWORD, sdp.encode())}")
        # Rebuild with the extra header before Content-Length (order is irrelevant)
        headers = [h for h in headers if not h.startswith("Authorization:")]
        headers.insert(4, f"Authorization: {digest_response('INVITE', uri, username, realm, nonce, PASSWORD, sdp.encode())}")
        send_message(stream, (f"INVITE {uri} SIP/2.0\r\n" + "\r\n".join(headers) + "\r\n\r\n" + sdp).encode(), transport, port)
        while True:
            response = read_message(stream) if transport != "UDP" else parse_message(sock.recv(65535))
            if response.method == "SIP/2.0" and response.status_code != 100:
                break
    ok = response.status_code == 200
    print(f"[{transport}] INVITE {number} srtp={srtp} -> {response.status_code} {response.reason}")
    if not ok:
        return False
    answer_sdp = response.body.decode()
    app_ip, app_port = None, None
    for line in answer_sdp.splitlines():
        if line.lower().startswith("c=in ip4 "):
            app_ip = line.split()[2]
        elif line.lower().startswith("m=audio "):
            app_port = int(line.split()[1])
    answer_crypto = None
    for line in answer_sdp.splitlines():
        if line.lower().startswith("a=crypto:"):
            answer_crypto = line
            break
    use_srtp = answer_crypto is not None
    if use_srtp:
        # SDES echoes the offered key/salt; use the values we offered.
        tx_policy = pylibsrtp.Policy(key=key + salt, ssrc_type=pylibsrtp.Policy.SSRC_ANY_OUTBOUND,
                                    srtp_profile=pylibsrtp.Policy.SRTP_PROFILE_AES128_CM_SHA1_80)
        rx_policy = pylibsrtp.Policy(key=key + salt, ssrc_type=pylibsrtp.Policy.SSRC_ANY_INBOUND,
                                    srtp_profile=pylibsrtp.Policy.SRTP_PROFILE_AES128_CM_SHA1_80)
        tx, rx = pylibsrtp.Session(tx_policy), pylibsrtp.Session(rx_policy)
    # ACK
    to_header = next(v for k, v in response.headers if k.lower() == "to")
    ack = (f"ACK {uri} SIP/2.0\r\n"
           f"Via: SIP/2.0/{transport} {HOST}:{port};branch=z9hG4bK-ack\r\n"
           f"From: <sip:{username}@{HOST}>;tag=caller\r\n"
           f"To: {to_header}\r\n"
           f"Call-ID: {call_id}\r\n"
           f"CSeq: 1 ACK\r\n"
           f"Content-Length: 0\r\n\r\n")
    send_message(stream, ack.encode(), transport, port)
    # Media: receive for ~2.5s while sending RTP.
    stop = time.time() + 2.5
    received = 0
    sent = 0
    seq = 1000
    ts = 0
    ssrc = 0x0BADFACE
    rtp_sock.settimeout(0.5)
    while time.time() < stop:
        packet = struct.pack("!BBHII", 0x80, 0, seq & 0xFFFF, ts & 0xFFFFFFFF, ssrc) + b"\xf0" * 160
        if use_srtp:
            try:
                packet = tx.protect(packet)
            except Exception:
                print("client SRTP protect failed")
                break
        try:
            rtp_sock.sendto(packet, ("127.0.0.1", app_port))
            sent += 1
        except OSError:
            pass
        try:
            data, _ = rtp_sock.recvfrom(2048)
            if use_srtp:
                try:
                    data = rx.unprotect(data)
                except Exception:
                    continue
            received += 1
        except socket.timeout:
            pass
        seq += 1
        ts += 160
    # BYE
    bye = (f"BYE {uri} SIP/2.0\r\n"
           f"Via: SIP/2.0/{transport} {HOST}:{port};branch=z9hG4bK-bye\r\n"
           f"From: <sip:{username}@{HOST}>;tag=caller\r\n"
           f"To: {to_header}\r\n"
           f"Call-ID: {call_id}\r\n"
           f"CSeq: 2 BYE\r\n"
           f"Content-Length: 0\r\n\r\n")
    send_message(stream, bye.encode(), transport, port)
    bye_response = read_message(stream) if transport != "UDP" else parse_message(sock.recv(65535))
    print(f"[{transport}] BYE -> {bye_response.status_code} {bye_response.reason} "
          f"media sent={sent} received={received} srtp={use_srtp}")
    if transport != "UDP":
        stream.close()
    else:
        sock.close()
    return ok and received > 10 and sent > 10


def main():
    failures = 0
    for transport, port in (("UDP", 5060), ("TCP", 5060), ("TLS", 5061)):
        if not register(transport, port, f"smoke-{transport.lower()}@127.0.0.1"):
            failures += 1
            continue
        if not invite(transport, port, "1000", False, f"smoke-{transport.lower()}@127.0.0.1"):
            failures += 1
        if not invite(transport, port, "1000", True, f"smoke-{transport.lower()}@127.0.0.1"):
            failures += 1
    print("SMOKE", "PASS" if failures == 0 else f"FAIL ({failures})")
    return 0 if failures == 0 else 1


if __name__ == "__main__":
    sys.exit(main())