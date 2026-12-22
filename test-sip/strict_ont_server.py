#!/usr/bin/env python3
"""Fake strict JioFiber/AirFiber ONT for the `request_account` 400 test.

Some ONT models answer the old hand-written request to
`http://<router>:8080/request_account` (origin-form GET, bare `Host`, no
other headers) with `400 Bad Request`. RusTone avoids this because it sends
the request through `ureq` 3.4.2: origin-form GET, `Host: <host>:<port>`,
`accept-encoding: gzip`, `user-agent: ureq/3.4.2`, `accept: */*`, keep-alive.

This server behaves like one of those strict ONTs:

* `GET /request_account` with all of the ureq shape -> 200 JSON, `Content-Length`,
  and the socket is kept open for a moment (keep-alive).
* Anything else -> 400, with a short reason in the body.

Every request is logged (request line + headers + answer status) so a test can
show the 400 for the old request and the 200 for the RusTone-style retry.

Usage:
    python strict_ont_server.py --host 0.0.0.0 --port 8080 --log strict_ont.log
"""

import argparse
import json
import socket
import socketserver
import sys
import threading
import time

ACCOUNT = {
    "imsi": "000005550100001",
    "msisdn": "5550100001",
    "mcc": "405",
    "mnc": "870",
    "mode": "JFake",
    "mac_address": "02:00:00:00:00:01",
    "SerialNumber": "FAKEONT0001",
    "JTCAutoWhitelist": "true",
    "CentralizedCallBlocking": "false",
    "CentralizedCallWaiting": "true",
    "VoiceMailSupport": "true",
    "SmsSupport": "true",
}

LOG_LOCK = threading.Lock()
LOG_PATH = None
PORT = 8080
KEEP_ALIVE_SECONDS = 1.5


def log(line):
    with LOG_LOCK:
        print(line, flush=True)
        if LOG_PATH:
            with open(LOG_PATH, "a", encoding="utf-8") as handle:
                handle.write(line + "\n")


def read_head(reader):
    lines = []
    while True:
        line = reader.readline()
        if not line:
            break
        text = line.decode("iso-8859-1").rstrip("\r\n")
        lines.append(text)
        if text == "":
            break
    return lines


def strict_problem(lines):
    """Why this request is not the RusTone/ureq shape, or None when it is."""
    if not lines:
        return "empty request"
    parts = lines[0].split(" ")
    if len(parts) != 3:
        return "malformed request line"
    method, target, version = parts
    if method != "GET" or target != "/request_account":
        return "unknown resource"
    if version != "HTTP/1.1":
        return "HTTP/1.1 expected"
    headers = {}
    for raw in lines[1:]:
        if ":" in raw:
            name, value = raw.split(":", 1)
            headers[name.strip().lower()] = value.strip()
    host = headers.get("host", "")
    if not host.endswith(":" + str(PORT)):
        return "Host must carry the port"
    if "ureq/" not in headers.get("user-agent", ""):
        return "User-Agent missing"
    if headers.get("accept", "") != "*/*":
        return "Accept missing"
    if "gzip" not in headers.get("accept-encoding", "").lower():
        return "Accept-Encoding missing"
    return None


class Handler(socketserver.StreamRequestHandler):
    def handle(self):
        try:
            lines = read_head(self.rfile)
        except OSError:
            return
        reason = strict_problem(lines)
        shown = " | ".join(lines[:8])
        if reason is not None:
            body = ("400 Bad Request: " + reason).encode()
            head = (
                "HTTP/1.1 400 Bad Request\r\n"
                "Content-Type: text/plain\r\n"
                "Content-Length: %d\r\n"
                "Connection: close\r\n"
                "\r\n" % len(body)
            ).encode()
            try:
                self.wfile.write(head + body)
                self.wfile.flush()
            except OSError:
                pass
            log("400 %s <- %s" % (reason, shown))
            return

        body = json.dumps(ACCOUNT, separators=(",", ":")).encode()
        head = (
            "HTTP/1.1 200 OK\r\n"
            "Content-Type: text/json\r\n"
            "Content-Length: %d\r\n"
            "Connection: Keep-Alive\r\n"
            "\r\n" % len(body)
        ).encode()
        try:
            self.wfile.write(head + body)
            self.wfile.flush()
        except OSError:
            return
        log("200 ok <- %s" % shown)
        # A keep-alive server keeps the socket open after the answer.
        time.sleep(KEEP_ALIVE_SECONDS)


class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=8080)
    parser.add_argument("--log", default=None)
    args = parser.parse_args()

    global LOG_PATH, PORT
    LOG_PATH = args.log
    PORT = args.port
    if LOG_PATH:
        open(LOG_PATH, "w", encoding="utf-8").close()
    with Server((args.host, args.port), Handler) as server:
        log("strict fake ONT listening on %s:%d" % (args.host, args.port))
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
