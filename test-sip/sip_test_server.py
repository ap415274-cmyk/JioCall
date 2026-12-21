#!/usr/bin/env python3
"""Minimal SIP registrar/UAS used to exercise JioCall's custom SIP settings.

It listens for UDP/TCP/TLS SIP, answers REGISTER with Digest MD5, and answers
INVITE for the test numbers:

  1000  auto     - SRTP if the offer has SDES crypto, otherwise RTP
  1001  rtp-only - always answers plain RTP (negative test for SRTP mandatory)

No 1002: a server cannot invent an SDES key the offerer does not know.

Media is ordinary UDP RTP/SRTP, independent of the SIP transport.  The server
is intentionally small: no re-INVITE/hold, no early media, no DTLS-SRTP.
"""

import argparse
import base64
import hashlib
import hmac
import os
import secrets
import socket
import ssl
import threading
import time
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone

try:
    import pylibsrtp
except ImportError:  # pragma: no cover
    pylibsrtp = None

PASSWORD = "testpass"
TEST_HOST = "10.0.2.2"
SRTP_PROFILE_AES_CM = pylibsrtp.Policy.SRTP_PROFILE_AES128_CM_SHA1_80 if pylibsrtp else None
SRTP_PROFILE_AEAD_GCM = pylibsrtp.Policy.SRTP_PROFILE_AEAD_AES_128_GCM if pylibsrtp else None


def md5(value: str) -> str:
    return hashlib.md5(value.encode()).hexdigest()


def log_lock():
    return _log_lock


_log_lock = threading.Lock()


def log(message: str, log_path: str | None = None):
    line = f"{time.strftime('%H:%M:%S')} {message}"
    with _log_lock:
        print(line, flush=True)
        if log_path:
            try:
                with open(log_path, "a", encoding="utf-8") as handle:
                    handle.write(line + "\n")
            except OSError:
                pass


@dataclass
class Message:
    method: str
    uri: str
    version: str
    headers: list
    body: bytes
    status_code: int = 0
    reason: str = ""

    def header(self, name: str) -> str:
        lower = name.lower()
        for key, value in self.headers:
            if key.lower() == lower:
                return value
        return ""

    def header_lines(self, name: str) -> list:
        lower = name.lower()
        return [value for key, value in self.headers if key.lower() == lower]


@dataclass
class Call:
    call_id: str
    number: str
    transport: str
    peer: tuple
    use_srtp: bool
    crypto_line: str
    media_sock: socket.socket
    media_port: int
    app_media: tuple
    tx: object = None
    rx: object = None
    seq: int = 1000
    ts: int = 160000
    ssrc: int = 0
    packets_tx: int = 0
    packets_rx: int = 0
    srtp_errors: int = 0
    started: float = 0.0
    stop: threading.Event = field(default_factory=threading.Event)
    send_thread: threading.Thread = None
    recv_thread: threading.Thread = None


def parse_message(data: bytes) -> Message:
    head, sep, rest = data.partition(b"\r\n\r\n")
    if not sep:
        head, rest = data.split(b"\n\n", 1)
        head = head.replace(b"\n", b"\r\n")
        sep = b"\r\n\r\n"
    lines = head.decode("utf-8", errors="replace").split("\r\n")
    first = lines[0].split(" ", 2)
    status, reason = 0, ""
    if first[0] == "SIP/2.0" and len(first) >= 2 and first[1].isdigit():
        status, reason = int(first[1]), (first[2] if len(first) > 2 else "")
        method, uri, version = "SIP/2.0", "", "SIP/2.0"
    else:
        method, uri, version = first[0], first[1], first[2]
    headers = []
    for line in lines[1:]:
        if ":" in line:
            name, value = line.split(":", 1)
            headers.append((name.strip(), value.strip()))
    length = 0
    for name, value in headers:
        if name.lower() == "content-length":
            length = int(value or "0")
            break
    body = rest[:length] if length else b""
    return Message(method, uri, version, headers, body, status, reason)


def build_message(method: str, uri: str, headers: list, body: bytes = b"") -> bytes:
    head = [f"{method} {uri} SIP/2.0"]
    head.extend(f"{name}: {value}" for name, value in headers)
    head.append(f"Content-Length: {len(body)}")
    return ("\r\n".join(head) + "\r\n\r\n").encode() + body


def build_response(status: int, reason: str, headers: list, body: bytes = b"") -> bytes:
    head = [f"SIP/2.0 {status} {reason}"]
    head.extend(f"{name}: {value}" for name, value in headers)
    head.append(f"Content-Length: {len(body)}")
    return ("\r\n".join(head) + "\r\n\r\n").encode() + body


def response_to(msg: Message, status: int, reason: str, extra: list, body: bytes = b"",
                add_to_tag: bool = False) -> bytes:
    headers = []
    for name, value in msg.headers:
        if name.lower() in ("via", "from", "to", "call-id", "cseq", "content-type"):
            headers.append((name, value))
    if add_to_tag:
        to = next((value for name, value in headers if name.lower() == "to"), "")
        if to and ";tag=" not in to.lower():
            headers = [(name, f"{value};tag={secrets.token_hex(8)}" if name.lower() == "to" else value)
                       for name, value in headers]
    headers.extend(extra)
    if body and not any(name.lower() == "content-type" for name, _ in headers):
        headers.append(("Content-Type", "application/sdp"))
    return build_response(status, reason, headers, body)


def challenge(msg: Message, realm: str) -> bytes:
    nonce = secrets.token_hex(16)
    extra = [
        ("WWW-Authenticate", f'Digest realm="{realm}", nonce="{nonce}", qop="auth,auth-int", algorithm=MD5'),
    ]
    return response_to(msg, 401, "Unauthorized", extra)


def parse_digest(value: str) -> dict:
    value = value.strip()
    scheme, _, rest = value.partition(" ")
    if scheme.lower() in ("digest", "basic"):
        value = rest.strip()
    params = {}
    for part in value.split(","):
        if "=" not in part:
            continue
        key, val = part.split("=", 1)
        key = key.strip().lower()
        val = val.strip()
        if len(val) >= 2 and val[0] == '"' and val[-1] == '"':
            val = val[1:-1]
        params[key] = val
    return params


def digest_ok(msg: Message, params: dict, password: str = PASSWORD) -> bool:
    username = params.get("username", "")
    realm = params.get("realm", "")
    nonce = params.get("nonce", "")
    uri = params.get("uri") or msg.uri
    response = params.get("response", "")
    qop = params.get("qop", "")
    cnonce = params.get("cnonce", "")
    nc = params.get("nc", "")
    if not (username and realm and nonce and uri and response):
        return False
    ha1 = md5(f"{username}:{realm}:{password}")
    ha2 = md5(f"{msg.method}:{uri}")
    if "auth-int" in qop.split(","):
        ha2 = md5(f"{msg.method}:{uri}:{md5(msg.body.decode('utf-8', errors='replace'))}")
    if qop:
        expected = md5(f"{ha1}:{nonce}:{nc}:{cnonce}:{qop}:{ha2}")
    else:
        expected = md5(f"{ha1}:{nonce}:{ha2}")
    return hmac.compare_digest(expected, response)


def parse_crypto(line: str):
    """Return (profile_name, master_key_or_none) for an a=crypto line."""
    if not line:
        return None, None
    text = line.strip()
    if text.lower().startswith("a=crypto:"):
        text = text.split(":", 1)[1]
    tokens = text.replace(";", " ").split()
    if len(tokens) < 2:
        return None, None
    profile = tokens[1]
    inline = next((token for token in tokens if token.lower().startswith("inline:")), None)
    if not inline:
        return profile, None
    inline = inline[7:]
    chunks = inline.split(":")
    try:
        if len(chunks) == 2:
            key = base64.b64decode(chunks[0])
            salt = base64.b64decode(chunks[1])
            master = key + salt
        else:
            master = base64.b64decode(chunks[0])
    except Exception:
        return profile, None
    expected = None
    profile_u = profile.upper()
    if "AES_256_CM" in profile_u:
        expected = 46
    elif "AES_CM" in profile_u:
        expected = 30
    elif "AEAD_AES_128_GCM" in profile_u:
        expected = 28
    if expected is not None and len(master) != expected:
        return profile, None
    return profile, master


def srtp_profile_for(profile_name: str):
    """Return the pylibsrtp profile for an SDP suite name, or None if not supported."""
    profile_u = (profile_name or "").upper()
    if profile_u == "AEAD_AES_128_GCM":
        return SRTP_PROFILE_AEAD_GCM
    if profile_u == "AES_CM_128_HMAC_SHA1_80":
        return SRTP_PROFILE_AES_CM
    if profile_u == "AES_CM_128_HMAC_SHA1_32":
        return 2
    return None


def make_srtp_sessions(master: bytes, profile_name: str):
    profile = srtp_profile_for(profile_name)
    tx_policy = pylibsrtp.Policy(
        key=master,
        ssrc_type=pylibsrtp.Policy.SSRC_ANY_OUTBOUND,
        srtp_profile=profile,
    )
    rx_policy = pylibsrtp.Policy(
        key=master,
        ssrc_type=pylibsrtp.Policy.SSRC_ANY_INBOUND,
        srtp_profile=profile,
    )
    return pylibsrtp.Session(tx_policy), pylibsrtp.Session(rx_policy)


def find_media(sdp: str):
    lines = sdp.splitlines()
    audio_idx = None
    for index, line in enumerate(lines):
        if line.lower().startswith("m=audio "):
            audio_idx = index
            break
    if audio_idx is None:
        return None, None
    audio_port = int(lines[audio_idx].split()[1])
    c_ip = None
    for line in lines[audio_idx + 1:]:
        lower = line.lower()
        if lower.startswith("m=audio "):
            break
        if lower.startswith("c=in ip4 "):
            c_ip = line.split()[2]
            break
    if c_ip is None:
        for line in lines[:audio_idx]:
            if line.lower().startswith("c=in ip4 "):
                c_ip = line.split()[2]
                break
    return c_ip, audio_port


def build_answer_sdp(media_port: int, use_srtp: bool, crypto_line: str, advertise_host: str) -> str:
    profile = "RTP/SAVP" if use_srtp else "RTP/AVP"
    lines = [
        "v=0",
        f"o=- {int(time.time())} {int(time.time())} IN IP4 {advertise_host}",
        "s=JioCallTest",
        f"c=IN IP4 {advertise_host}",
        "t=0 0",
        f"m=audio {media_port} {profile} 0 8",
        "a=rtpmap:0 PCMU/8000",
        "a=rtpmap:8 PCMA/8000",
        "a=ptime:20",
    ]
    if use_srtp and crypto_line:
        lines.append(crypto_line)
    return "\r\n".join(lines) + "\r\n"


class Server:
    def __init__(self, args):
        self.args = args
        self.calls = {}
        self.lock = threading.Lock()
        self.nonces = {}

    def log(self, message: str):
        log(message, self.args.log)

    def send(self, conn, message: bytes):
        try:
            conn.sendall(message)
        except OSError:
            pass

    def handle(self, msg: Message, conn, peer, transport: str):
        realm = self.args.realm
        call = self.calls.get(msg.header("Call-ID"))
        if msg.method == "ACK" and call is None:
            # ACK for a non-2xx response (e.g. 401 challenge).  Never answer it.
            return
        if call is not None and msg.method in ("ACK", "BYE", "re-INVITE", "UPDATE"):
            if msg.method == "ACK":
                self.log(f"{transport} ACK call={call.call_id} number={call.number}")
                return
            if msg.method == "BYE":
                conn.sendall(response_to(msg, 200, "OK", [("Contact", f"<sip:{self.args.advertise_host}:{self.args.udp_port}>")]))
                self.log(f"{transport} BYE call={call.call_id} number={call.number} "
                         f"tx={call.packets_tx} rx={call.packets_rx} srtp_errors={call.srtp_errors}")
                call.stop.set()
                self.calls.pop(call.call_id, None)
                return
            if msg.method in ("re-INVITE", "UPDATE"):
                extra = [("Contact", f"<sip:{self.args.advertise_host}:{self.args.udp_port}>")]
                conn.sendall(response_to(msg, 200, "OK", extra, msg.body if msg.method == "re-INVITE" else b""))
                self.log(f"{transport} {msg.method} call={call.call_id} (accepted)")
                return

        auth = msg.header("Authorization")
        if not auth:
            self.log(f"{transport} 401 {msg.method} {msg.uri} from {peer}")
            conn.sendall(challenge(msg, realm))
            return
        params = parse_digest(auth)
        if not digest_ok(msg, params):
            self.log(f"{transport} 401-bad-auth {msg.method} {msg.uri} from {peer} user={params.get('username')}")
            conn.sendall(challenge(msg, realm))
            return
        user = params.get("username", "?")
        if msg.method == "REGISTER":
            expires = msg.header("Expires") or "300"
            extra = [
                ("Contact", f"<sip:{self.args.advertise_host}:{self.args.udp_port}>;expires={expires}"),
                ("Expires", expires),
            ]
            conn.sendall(response_to(msg, 200, "OK", extra))
            self.log(f"{transport} REGISTER ok user={user} expires={expires} from={peer}")
            return
        if msg.method == "OPTIONS":
            extra = [("Contact", f"<sip:{self.args.advertise_host}:{self.args.udp_port}>")]
            conn.sendall(response_to(msg, 200, "OK", extra))
            self.log(f"{transport} OPTIONS ok user={user} from={peer}")
            return
        if msg.method != "INVITE":
            conn.sendall(response_to(msg, 501, "Not Implemented", [("Contact", f"<sip:{self.args.advertise_host}:{self.args.udp_port}>")]))
            return

        number = self.number(msg.uri)
        if number not in ("1000", "1001"):
            conn.sendall(response_to(msg, 404, "Not Found", [("Contact", f"<sip:{self.args.advertise_host}:{self.args.udp_port}>")]))
            self.log(f"{transport} INVITE 404 number={number} user={user} from={peer}")
            return
        sdp = msg.body.decode("utf-8", errors="replace")
        crypto_line = None
        profile = None
        master = None
        offered = []
        for line in sdp.splitlines():
            if line.lower().startswith("a=crypto:"):
                offered.append(line)
        for line in offered:
            p, m = parse_crypto(line)
            # Pick the first offered suite this test server's libsrtp can run.
            if m is not None and srtp_profile_for(p) is not None and pylibsrtp is not None:
                crypto_line, profile, master = line, p, m
                break
        if crypto_line is None and offered:
            # Keep the first line so the 488 reply shows why nothing was usable.
            crypto_line = offered[0]
            profile, master = parse_crypto(crypto_line)
        use_srtp = number != "1001" and crypto_line is not None
        if use_srtp:
            if master is None or pylibsrtp is None:
                conn.sendall(response_to(msg, 488, "Not Acceptable Here",
                                        [("Warning", "399 testserver no usable SRTP key")]))
                self.log(f"{transport} INVITE 488 SRTP key missing number={number}")
                return
            if profile and "AES_CM" not in profile.upper() and "AES_256_CM" not in profile.upper() and "AEAD_AES_128_GCM" not in profile.upper():
                conn.sendall(response_to(msg, 488, "Not Acceptable Here",
                                        [("Warning", "399 testserver unsupported SRTP profile")]))
                self.log(f"{transport} INVITE 488 unsupported profile number={number} profile={profile}")
                return
        app_ip, app_port = find_media(sdp)
        if not app_ip or not app_port:
            conn.sendall(response_to(msg, 488, "Not Acceptable Here", [("Warning", "399 no audio media")]))
            self.log(f"{transport} INVITE 488 no audio number={number} sdp={sdp[:300]}")
            return
        media_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        media_sock.bind(("0.0.0.0", 0))
        media_port = media_sock.getsockname()[1]
        tx = rx = None
        if use_srtp:
            tx, rx = make_srtp_sessions(master, profile or "")
        call = Call(
            call_id=msg.header("Call-ID"),
            number=number,
            transport=transport,
            peer=peer,
            use_srtp=use_srtp,
            crypto_line=crypto_line or "",
            media_sock=media_sock,
            media_port=media_port,
            app_media=(app_ip, app_port),
            tx=tx,
            rx=rx,
            ssrc=secrets.randbits(32),
            started=time.time(),
        )
        with self.lock:
            self.calls[call.call_id] = call
        answer = build_answer_sdp(media_port, use_srtp, crypto_line or "", self.args.advertise_host).encode()
        extra = [
            ("Contact", f"<sip:{self.args.advertise_host}:{self.args.udp_port}>"),
            ("Content-Type", "application/sdp"),
        ]
        conn.sendall(response_to(msg, 100, "Trying", []))
        time.sleep(0.15)
        conn.sendall(response_to(msg, 200, "OK", extra, answer, add_to_tag=True))
        self.log(f"{transport} INVITE 200 number={number} user={user} "
                 f"srtp={'yes' if use_srtp else 'no'} profile={profile} crypto={(crypto_line or '')[:160]} "
                 f"app_media={app_ip}:{app_port} server_media={self.args.advertise_host}:{media_port} from={peer}")
        call.send_thread = threading.Thread(target=self.send_loop, args=(call,), daemon=True)
        call.recv_thread = threading.Thread(target=self.recv_loop, args=(call,), daemon=True)
        call.send_thread.start()
        call.recv_thread.start()

    @staticmethod
    def number(uri: str) -> str:
        if "sip:" in uri.lower() or "sips:" in uri.lower():
            uri = uri.split(":", 1)[1]
        user = uri.split("@", 1)[0]
        user = user.split(";", 1)[0]
        return user

    def send_loop(self, call: Call):
        interval = 0.02
        next_send = time.time()
        try:
            while not call.stop.is_set():
                now = time.time()
                if now < next_send:
                    time.sleep(min(next_send - now, 0.1))
                    continue
                next_send = now + interval
                payload = bytearray(b"\xf0" * 160)
                # A coarse 1 kHz-ish pattern, enough to prove audio flows.
                if (call.seq // 50) % 2:
                    payload = bytearray(b"\x7a" * 160)
                header = struct_pack(call.seq, call.ts, call.ssrc)
                packet = header + bytes(payload)
                if call.use_srtp and call.tx is not None:
                    try:
                        packet = call.tx.protect(packet)
                    except Exception:
                        call.srtp_errors += 1
                        continue
                try:
                    call.media_sock.sendto(packet, call.app_media)
                    call.packets_tx += 1
                except OSError:
                    pass
                call.seq += 1
                call.ts += 160
        except Exception as exc:
            self.log(f"send loop stopped for {call.call_id}: {exc}")

    def recv_loop(self, call: Call):
        call.media_sock.settimeout(1.0)
        try:
            while not call.stop.is_set():
                try:
                    data, addr = call.media_sock.recvfrom(2048)
                except socket.timeout:
                    continue
                except OSError:
                    break
                call.app_media = addr
                if call.use_srtp and call.rx is not None:
                    try:
                        data = call.rx.unprotect(data)
                    except Exception:
                        call.srtp_errors += 1
                        continue
                call.packets_rx += 1
        except Exception as exc:
            self.log(f"recv loop stopped for {call.call_id}: {exc}")


def struct_pack(seq: int, ts: int, ssrc: int) -> bytes:
    import struct
    return struct.pack("!BBHII", 0x80, 0, seq & 0xFFFF, ts & 0xFFFFFFFF, ssrc & 0xFFFFFFFF)


def serve_udp(server: Server, args):
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.bind((args.host, args.udp_port))
    log(f"UDP listening on {args.host}:{args.udp_port}", args.log)
    while True:
        data, addr = sock.recvfrom(65535)
        try:
            msg = parse_message(data)
            client = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            client.connect(addr)
            try:
                server.handle(msg, client, addr, "UDP")
            finally:
                client.close()
        except Exception as exc:
            log(f"UDP parse error from {addr}: {exc}", args.log)


def serve_tcp(server: Server, args):
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind((args.host, args.tcp_port))
    sock.listen(50)
    log(f"TCP listening on {args.host}:{args.tcp_port}", args.log)
    while True:
        conn, addr = sock.accept()
        threading.Thread(target=serve_tcp_client, args=(server, args, conn, addr), daemon=True).start()


def serve_tcp_client(server: Server, args, conn, addr):
    peer = (addr[0], addr[1])
    buffer = b""
    try:
        while True:
            chunk = conn.recv(65535)
            if not chunk:
                break
            buffer += chunk
            while True:
                # A SIP message over TCP ends at the Content-Length or at the
                # end of a message with no body.
                head, sep, rest = buffer.partition(b"\r\n\r\n")
                if not sep:
                    break
                lines = head.decode("utf-8", errors="replace").split("\r\n")
                headers = []
                for line in lines[1:]:
                    if ":" in line:
                        name, value = line.split(":", 1)
                        headers.append((name.strip(), value.strip()))
                length = 0
                for name, value in headers:
                    if name.lower() == "content-length":
                        length = int(value or "0")
                        break
                if len(rest) < length:
                    break
                message = parse_message(head + sep + rest[:length])
                buffer = rest[length:]
                server.handle(message, conn, peer, "TCP")
    except Exception as exc:
        log(f"TCP client {peer} error: {exc}", args.log)
    finally:
        conn.close()


def serve_tls(server: Server, args):
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(args.cert, args.key)
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind((args.host, args.tls_port))
    sock.listen(50)
    log(f"TLS listening on {args.host}:{args.tls_port}", args.log)
    while True:
        raw, addr = sock.accept()
        try:
            conn = context.wrap_socket(raw, server_side=True)
        except Exception as exc:
            log(f"TLS handshake failed from {addr}: {exc}", args.log)
            raw.close()
            continue
        threading.Thread(target=serve_tcp_client, args=(server, args, conn, addr), daemon=True).start()


def ensure_cert(args):
    if os.path.exists(args.cert) and os.path.exists(args.key):
        return
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import rsa
    from cryptography.x509.oid import NameOID

    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    subject = issuer = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, args.dns_name)])
    cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(issuer)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(datetime.now(timezone.utc) - timedelta(hours=1))
        .not_valid_after(datetime.now(timezone.utc) + timedelta(days=365))
        .add_extension(
            x509.SubjectAlternativeName([
                x509.DNSName(args.dns_name),
                x509.IPAddress(__import__("ipaddress").ip_address(args.advertise_host)),
                x509.DNSName("localhost"),
            ]),
            critical=False,
        )
        .sign(key, hashes.SHA256())
    )
    os.makedirs(os.path.dirname(args.cert) or ".", exist_ok=True)
    with open(args.key, "wb") as handle:
        handle.write(key.private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption(),
        ))
    with open(args.cert, "wb") as handle:
        handle.write(cert.public_bytes(serialization.Encoding.PEM))
    log(f"generated self-signed cert {args.cert}", args.log)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--udp-port", type=int, default=5060)
    parser.add_argument("--tcp-port", type=int, default=5060)
    parser.add_argument("--tls-port", type=int, default=5061)
    parser.add_argument("--dns-name", default="10.0.2.2.nip.io")
    parser.add_argument("--realm", default="10.0.2.2.nip.io")
    parser.add_argument("--advertise-host", default="10.0.2.2")
    parser.add_argument("--cert", default=os.path.join(os.path.dirname(__file__), "certs", "sip-test.pem"))
    parser.add_argument("--key", default=os.path.join(os.path.dirname(__file__), "certs", "sip-test-key.pem"))
    parser.add_argument("--log", default=os.path.join(os.path.dirname(__file__), "sip_server.log"))
    args = parser.parse_args()
    if pylibsrtp is None:
        raise SystemExit("pylibsrtp is required (python -m pip install pylibsrtp)")
    ensure_cert(args)
    server = Server(args)
    threads = [
        threading.Thread(target=serve_udp, args=(server, args), daemon=True),
        threading.Thread(target=serve_tcp, args=(server, args), daemon=True),
        threading.Thread(target=serve_tls, args=(server, args), daemon=True),
    ]
    for thread in threads:
        thread.start()
    log(f"SIP test server ready (udp={args.udp_port} tcp={args.tcp_port} tls={args.tls_port})", args.log)
    try:
        while True:
            time.sleep(3600)
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()