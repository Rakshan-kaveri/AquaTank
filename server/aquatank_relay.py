#!/usr/bin/env python3
"""
AquaTank relay: lets the AquaTank app reach the two ESP32s from anywhere.

    ESP32 --(keeps asking "anything for me?")--> relay <--(request)-- app

The ESP32s only ever connect outwards, so the home router needs no open port.
Nothing but Python 3.8+ is needed. It listens on 127.0.0.1 only: a web server with
HTTPS (Caddy or a Cloudflare Tunnel) sits in front of it, see install.sh.

Who may do what
  X-Key: device key   the ESP32s: /device/poll
  X-Key: app key      the app:    /app/ping, /app/devices, /d/<ground|roof>/...
Both keys are derived from one house key, which only the app and this server know.

A command is never stored for later. It is handed to an ESP32 that is waiting right now,
or refused. An old "start the pump" can therefore never run late.
"""
import hashlib
import hmac
import json
import os
import re
import signal
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

VERSION = "1.0.0"
DEVICES = ("ground", "roof")
POLL_S = float(os.environ.get("AQUATANK_POLL_S", 20))   # how long an ESP32's question is held open
ONLINE_S = POLL_S + 25                                  # no word for this long = offline
REPLY_S = float(os.environ.get("AQUATANK_REPLY_S", 12)) # how long the app waits for an answer
MAX_BODY = 128 * 1024
MAX_CLIENTS = 100
STATE_FILE = os.path.join(os.environ.get("STATE_DIRECTORY", "."), "last.json")

# What the app may ask for over the internet. Everything else stays home-only,
# above all /api/sensor (fake levels), /api/cloud and /api/ap (keys and passwords).
ALLOWED = {
    "ground": {
        "GET": {"/api/hello", "/api/status", "/api/settings", "/api/log", "/api/history"},
        "POST": {"/api/pump/start", "/api/pump/stop", "/api/pump/assume", "/api/auto", "/api/alarm/clear",
                 "/api/servo/test-off", "/api/settings", "/api/settings/reset"},
    },
    "roof": {"GET": {"/api/hello", "/api/status", "/api/history"}, "POST": set()},
}


def derive(house_key: str, who: str) -> str:
    return hashlib.sha256(f"aquatank:{who}:{house_key}".encode()).hexdigest()


class Request:
    __slots__ = ("rid", "method", "path", "body", "done", "code", "reply", "taken", "cancelled")

    def __init__(self, rid, method, path, body):
        self.rid, self.method, self.path, self.body = rid, method, path, body
        self.done = threading.Event()
        self.code, self.reply = 504, b""
        self.taken = self.cancelled = False


class Device:
    def __init__(self, name):
        self.name = name
        self.cond = threading.Condition()
        self.queue = []           # waiting to be handed over
        self.sent = {}            # handed over, answer not here yet
        self.turn = 0             # only the newest poll of a device may take requests
        self.waiting = False
        self.seen = 0.0           # monotonic
        self.seq = 0
        self.last = None          # its last status, for when it is offline
        self.last_at = 0.0        # wall clock

    def online(self):
        return self.seen > 0 and time.monotonic() - self.seen < ONLINE_S

    def note_status(self, raw):
        try:
            st = json.loads(raw)
        except ValueError:
            return
        if isinstance(st, dict) and "level" in st:
            self.last, self.last_at = st, time.time()


class Relay:
    def __init__(self, house_key):
        self.device_key = derive(house_key, "device")
        self.app_key = derive(house_key, "app")
        self.devices = {n: Device(n) for n in DEVICES}
        self.saved_at = 0.0
        self.save_lock = threading.Lock()
        try:
            with open(STATE_FILE) as f:
                for n, v in json.load(f).items():
                    if n in self.devices:
                        self.devices[n].last, self.devices[n].last_at = v["status"], v["at"]
        except (OSError, ValueError, KeyError, TypeError, AttributeError):
            pass

    def save(self, force=False):
        with self.save_lock:
            if not force and time.monotonic() - self.saved_at < 60:
                return
            self.saved_at = time.monotonic()
            data = {n: {"status": d.last, "at": d.last_at} for n, d in self.devices.items() if d.last}
            try:
                with open(STATE_FILE + ".tmp", "w") as f:
                    json.dump(data, f)
                os.replace(STATE_FILE + ".tmp", STATE_FILE)
            except OSError as e:
                print("could not save the last status:", e, file=sys.stderr)

    # ------------------------------------------------------------ ESP32 side
    def poll(self, dev, reply_id, reply_code, body):
        """The ESP32 delivers its last answer (or its status) and waits for the next request."""
        with dev.cond:
            dev.seen = time.monotonic()
            dev.turn += 1
            turn = dev.turn
            if reply_id:
                req = dev.sent.pop(reply_id, None)
                if req:
                    req.code, req.reply = reply_code, body
                    if req.method == "GET" and req.path == "/api/status" and reply_code == 200:
                        dev.note_status(body)
                    req.done.set()
            elif body:
                dev.note_status(body)
            dev.cond.notify_all()                       # an older poll of this device gives up now
            until = time.monotonic() + POLL_S
            req = None
            while dev.turn == turn:
                while dev.queue and dev.queue[0].cancelled:
                    dev.queue.pop(0)
                if dev.queue:
                    req = dev.queue.pop(0)
                    req.taken = True
                    dev.sent[req.rid] = req
                    break
                left = until - time.monotonic()
                if left <= 0:
                    break
                dev.waiting = True
                dev.cond.wait(left)
            if dev.turn == turn:
                dev.waiting = False
                dev.seen = time.monotonic()
        self.save()
        if req is None:
            return None
        return {"rid": req.rid, "method": req.method, "path": req.path, "body": req.body, "at": int(time.time())}

    # ------------------------------------------------------------ app side
    def ask(self, dev, method, path, body):
        with dev.cond:
            if not dev.online():
                return 503, json.dumps({"error": "offline", "device": dev.name,
                                        "ageS": int(time.time() - dev.last_at) if dev.last else -1}).encode()
            if len(dev.queue) >= 8:
                return 429, b'{"error":"The ESP32 is busy, try again"}'
            dev.seq += 1
            req = Request(f"{dev.seq}-{os.urandom(4).hex()}", method, path, body)
            dev.queue.append(req)
            dev.cond.notify_all()
        if req.done.wait(REPLY_S):
            return req.code, req.reply
        with dev.cond:
            req.cancelled = True                        # not handed over yet: it never will be
            dev.sent.pop(req.rid, None)
            taken = req.taken
        if taken:
            return 504, b'{"error":"No reply from the ESP32. The command may still have reached it.","taken":true}'
        return 504, b'{"error":"The ESP32 did not pick this up, so nothing was done.","taken":false}'


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "AquaTank"
    sys_version = ""
    timeout = 75
    relay = None
    slots = threading.BoundedSemaphore(MAX_CLIENTS)

    def handle(self):
        if not self.slots.acquire(blocking=False):
            self.close_connection = True
            return
        try:
            super().handle()
        except (ConnectionError, TimeoutError, BrokenPipeError):
            pass
        finally:
            self.slots.release()

    def log_message(self, fmt, *args):
        pass                                            # no addresses or paths in the logs

    def reply(self, code, body=b"", ctype="application/json"):
        if isinstance(body, dict):
            body = json.dumps(body).encode()
        self.send_response(code)
        if code != 204:
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        if code != 204 and self.command != "HEAD":
            self.wfile.write(body)

    def read_body(self):
        """The request body, or None when it is unusable (the connection is then closed)."""
        try:
            n = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            n = -1
        if n < 0 or n > MAX_BODY or self.headers.get("Transfer-Encoding"):
            self.close_connection = True
            return None
        return self.rfile.read(n) if n else b""

    def key_is(self, want):
        return hmac.compare_digest((self.headers.get("X-Key") or "").encode("utf-8", "replace"), want.encode())

    def do_GET(self):
        self.route()

    def do_POST(self):
        self.route()

    def route(self):
        body = self.read_body()
        if body is None:
            return self.reply(413, {"error": "bad or too large body"})
        path, _, query = self.path.partition("?")
        r = self.relay
        if path == "/healthz" and self.command == "GET":
            return self.reply(200, {"ok": True, "service": "aquatank-relay", "version": VERSION})

        if path == "/device/poll" and self.command == "POST":
            if not self.key_is(r.device_key):
                return self.reply(401, {"error": "wrong key"})
            dev = r.devices.get(self.headers.get("X-Device") or "")
            if not dev:
                return self.reply(400, {"error": "unknown device"})
            try:
                code = int(self.headers.get("X-Reply-Code") or 0)
            except ValueError:
                code = 0
            nxt = r.poll(dev, self.headers.get("X-Reply-Id"), code if 200 <= code <= 599 else 502, body)
            return self.reply(200, nxt) if nxt else self.reply(204)

        # everything below is the app's side
        if not self.key_is(r.app_key):
            return self.reply(401, {"error": "wrong key"})
        if path == "/app/ping":
            return self.reply(200, {"ok": True, "service": "aquatank-relay", "version": VERSION})
        if path == "/app/devices":
            now = time.time()
            return self.reply(200, {n: {"online": d.online(), "lastS": int(now - d.last_at) if d.last else -1}
                                    for n, d in r.devices.items()})
        m = re.fullmatch(r"/d/([a-z]+)(/.*)", path)
        dev = r.devices.get(m.group(1)) if m else None
        if not dev:
            return self.reply(404, {"error": "not found"})
        sub = m.group(2)
        if sub == "/last" and self.command == "GET":
            if not dev.last:
                return self.reply(404, {"error": "nothing yet"})
            return self.reply(200, {"ageS": max(0, int(time.time() - dev.last_at)), "status": dev.last})
        if sub not in ALLOWED[dev.name].get(self.command, ()):
            return self.reply(403, {"error": "not available over the internet"})
        if query and not re.fullmatch(r"[a-z]+=\d+(&[a-z]+=\d+)*", query):
            return self.reply(400, {"error": "bad query"})
        try:
            text = body.decode()
            if text:
                json.loads(text)
        except ValueError:
            return self.reply(400, {"error": "bad json"})
        code, out = r.ask(dev, self.command, sub + ("?" + query if query else ""), text)
        return self.reply(code, out)


def main():
    key_file = os.environ.get("AQUATANK_KEY_FILE", "/etc/aquatank/house.key")
    cred = os.environ.get("CREDENTIALS_DIRECTORY")
    if cred:
        key_file = os.path.join(cred, "house.key")
    with open(key_file) as f:
        house_key = f.read().strip()
    if len(house_key) < 32:
        sys.exit("the house key is too short")
    Handler.relay = Relay(house_key)
    port = int(os.environ.get("AQUATANK_PORT", 8787))
    srv = ThreadingHTTPServer(("127.0.0.1", port), Handler)
    srv.daemon_threads = True
    signal.signal(signal.SIGTERM, lambda *_: threading.Thread(target=srv.shutdown).start())
    print(f"AquaTank relay {VERSION} on 127.0.0.1:{port}", flush=True)
    srv.serve_forever()
    Handler.relay.save(force=True)


if __name__ == "__main__":
    main()
