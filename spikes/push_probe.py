#!/usr/bin/env python3
"""Spike 0a: listen to Nextcloud Client Push (notify_push) and log what arrives.

Standard library only. Prompts for the username and an *app password*
(Nextcloud → Settings → Security → "Create new app password"). The password
is never written to the log or to disk.

Usage:  python3 spikes/push_probe.py [https://share.mayfirst.org]
Stop with Ctrl+C. The log goes to spikes/push_probe.log.
"""
import base64, getpass, json, os, socket, ssl, struct, sys, time, urllib.request
from urllib.parse import urlparse

SERVER = (sys.argv[1] if len(sys.argv) > 1 else "https://share.mayfirst.org").rstrip("/")
LOG = os.path.join(os.path.dirname(os.path.abspath(__file__)), "push_probe.log")


def log(msg):
    line = f"{time.strftime('%Y-%m-%d %H:%M:%S')}  {msg}"
    print(line, flush=True)
    with open(LOG, "a") as f:
        f.write(line + "\n")


def capabilities(user, pw):
    req = urllib.request.Request(
        f"{SERVER}/ocs/v2.php/cloud/capabilities?format=json",
        headers={"OCS-APIRequest": "true",
                 "Authorization": "Basic " + base64.b64encode(f"{user}:{pw}".encode()).decode()})
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.load(r)["ocs"]["data"]


# --- minimal WebSocket client (RFC 6455) ---------------------------------

class WS:
    def __init__(self, url):
        u = urlparse(url)
        port = u.port or (443 if u.scheme == "wss" else 80)
        raw = socket.create_connection((u.hostname, port), timeout=30)
        self.s = ssl.create_default_context().wrap_socket(raw, server_hostname=u.hostname) if u.scheme == "wss" else raw
        key = base64.b64encode(os.urandom(16)).decode()
        path = u.path or "/"
        self.s.sendall((f"GET {path} HTTP/1.1\r\nHost: {u.hostname}\r\nUpgrade: websocket\r\n"
                        f"Connection: Upgrade\r\nSec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n\r\n").encode())
        head = b""
        while b"\r\n\r\n" not in head:
            chunk = self.s.recv(1)
            if not chunk:
                raise ConnectionError("closed during handshake")
            head += chunk
        status = head.split(b"\r\n", 1)[0].decode()
        if " 101 " not in status:
            raise ConnectionError(f"handshake failed: {status}")
        self.s.settimeout(None)

    def _recvn(self, n):
        buf = b""
        while len(buf) < n:
            chunk = self.s.recv(n - len(buf))
            if not chunk:
                raise ConnectionError("socket closed")
            buf += chunk
        return buf

    def send(self, payload, opcode=0x1):
        data = payload.encode() if isinstance(payload, str) else payload
        mask = os.urandom(4)
        n = len(data)
        hdr = bytes([0x80 | opcode])
        if n < 126:
            hdr += bytes([0x80 | n])
        elif n < 65536:
            hdr += bytes([0x80 | 126]) + struct.pack("!H", n)
        else:
            hdr += bytes([0x80 | 127]) + struct.pack("!Q", n)
        self.s.sendall(hdr + mask + bytes(b ^ mask[i % 4] for i, b in enumerate(data)))

    def recv(self):
        """Return (opcode, bytes). Answers pings itself and reports them."""
        b1, b2 = self._recvn(2)
        opcode, n = b1 & 0x0F, b2 & 0x7F
        if n == 126:
            n = struct.unpack("!H", self._recvn(2))[0]
        elif n == 127:
            n = struct.unpack("!Q", self._recvn(8))[0]
        mask = self._recvn(4) if b2 & 0x80 else None
        data = self._recvn(n)
        if mask:
            data = bytes(b ^ mask[i % 4] for i, b in enumerate(data))
        if opcode == 0x9:
            self.send(data, opcode=0xA)
        return opcode, data


# --------------------------------------------------------------------------

def main():
    user = input(f"Nextcloud username on {SERVER}: ").strip()
    pw = getpass.getpass("App password (not shown): ")

    caps = capabilities(user, pw)
    log(f"server {caps['version']['string']}")
    np = caps["capabilities"].get("notify_push")
    log(f"notify_push capability: {json.dumps(np)}")
    if not np:
        log("No notify_push capability for this account. Stopping.")
        return
    ws_url = np["endpoints"]["websocket"]

    attempt = 0
    while True:
        attempt += 1
        start = time.time()
        try:
            ws = WS(ws_url)
            log(f"[conn {attempt}] connected to {ws_url}")
            ws.send(user)
            ws.send(pw)
            ws.send("listen notify_file_id")
            pings = 0
            while True:
                op, data = ws.recv()
                if op == 0x1:
                    log(f"[conn {attempt}] msg: {data.decode(errors='replace')}")
                elif op == 0x9:
                    pings += 1
                    if pings == 1 or pings % 20 == 0:
                        log(f"[conn {attempt}] server ping #{pings} (answered)")
                elif op == 0x8:
                    code = struct.unpack('!H', data[:2])[0] if len(data) >= 2 else None
                    log(f"[conn {attempt}] server closed, code {code}, reason {data[2:].decode(errors='replace')!r}")
                    break
        except KeyboardInterrupt:
            log(f"[conn {attempt}] stopped by user after {time.time() - start:.0f}s")
            return
        except Exception as e:
            log(f"[conn {attempt}] error: {e!r}")
        log(f"[conn {attempt}] lasted {time.time() - start:.0f}s; reconnecting in 10s")
        try:
            time.sleep(10)
        except KeyboardInterrupt:
            return


if __name__ == "__main__":
    main()
