#!/usr/bin/env python3
"""Anywhere Pure-Native Ephemeral In-Memory HC Reverse & Cross-Node Peer Hub.

Streamed directly over stdin (`python3 -B -u - <cmd> ...`) via `hc machine.exec`:
- Zero `.py` files written to the remote host
- Single-instance detached daemon via `os.fork() + os.setsid()` on 0600 `~/.cache/anywhere-peers/hub.sock`
- Automatically exits and removes socket/lock files after 60s idle with zero active links
- Omits `--temp` on `hc machine add` so native `hc` & Herdr GUI sync spaces cleanly;
  lifecycle and ownership rely strictly on `ANYWHERE_PEER_ID=<linkId>` + stdin-EOF/TTL watchdog.
"""
import base64
import fcntl
import hmac
import json
import os
import re
import secrets
import select
import shlex
import shutil
import signal
import socket
import socketserver
import stat
import subprocess
import sys
import threading
import time
import urllib.parse

CACHE_DIR = os.path.expanduser("~/.cache/anywhere-peers")
SOCK_PATH = os.path.join(CACHE_DIR, "hub.sock")
LOCK_PATH = os.path.join(CACHE_DIR, "hub.lock")
PID_PATH = os.path.join(CACHE_DIR, "hub.pid")

IDLE_EXIT_SEC = 60.0
HANDSHAKE_TIMEOUT_SEC = 8.0
SSH_ALLOC_TIMEOUT_SEC = 18.0
ARM_ACK_TIMEOUT_SEC = 6.0
CLEANUP_WAIT_SEC = 8.5
MAX_AUTH_FAILURES = 10
MAX_CONCURRENT_SESSIONS = 24
HC_NAME_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,31}$")
SSH_JUMP_RE = re.compile(r"(?:^|\s)-J\s+([^\s'\"]+)")
SSH_PROXYJUMP_RE = re.compile(r"ProxyJump=([^\s'\"]+)", re.IGNORECASE)

REMOTE_VIA_BRIDGE_PY = r"""
import os, select, socket, sys
port = int(sys.argv[1])
token = sys.argv[2]
s = socket.create_connection(("127.0.0.1", port), timeout=10)
s.settimeout(10)
s.sendall(f"ANYWHERE_HC_AUTH {token}\n".encode("ascii"))
buf = b""
while b"\n" not in buf and len(buf) < 64:
    c = s.recv(64 - len(buf))
    if not c:
        sys.exit(2)
    buf += c
line, extra = buf.split(b"\n", 1)
if line != b"OK":
    sys.exit(3)
s.settimeout(None)
in_fd, out_fd, s_fd = sys.stdin.fileno(), sys.stdout.fileno(), s.fileno()
if extra:
    os.write(out_fd, extra)
in_open = True
while True:
    rlist = [s_fd] + ([in_fd] if in_open else [])
    r, _, _ = select.select(rlist, [], [], 30.0)
    if s_fd in r:
        data = os.read(s_fd, 32768)
        if not data:
            break
        mv = memoryview(data)
        while mv:
            w = os.write(out_fd, mv)
            mv = mv[w:]
    if in_open and in_fd in r:
        data = os.read(in_fd, 32768)
        if not data:
            in_open = False
            try:
                s.shutdown(socket.SHUT_WR)
            except OSError:
                pass
        else:
            s.sendall(data)
"""

CONSUMER_WATCHDOG_PY = r"""
import json, os, select, shutil, signal, subprocess, sys, time
ttl_sec = int(sys.argv[1]) if len(sys.argv) > 1 else 0
deadline = (time.monotonic() + ttl_sec) if ttl_sec > 0 else None
armed_alias = None
armed_owner = None

def find_hc():
    p = shutil.which("hc")
    if p:
        return p
    for c in (os.path.expanduser("~/.local/bin/hc"), "/opt/homebrew/bin/hc", "/usr/local/bin/hc"):
        if os.path.isfile(c) and os.access(c, os.X_OK):
            return c
    return None

def is_owned(entry, owner_tag):
    if not isinstance(entry, dict) or entry.get("via") is False:
        return False
    tgt = str(entry.get("target") or "")
    return bool(owner_tag) and (owner_tag in tgt)

def cleanup_alias():
    if not armed_alias or not armed_owner:
        return None
    hc = find_hc()
    if not hc:
        return False
    try:
        ls = subprocess.run([hc, "machine", "ls", "--json"], capture_output=True, text=True, timeout=8)
        if ls.returncode != 0:
            return False
        items = json.loads(ls.stdout or "{}").get("machines") or []
        ent = next((m for m in items if isinstance(m, dict) and m.get("name") == armed_alias), None)
        if ent is None:
            return True
        if not is_owned(ent, armed_owner):
            return True
        rm = subprocess.run([hc, "machine", "rm", armed_alias, "--json"], capture_output=True, text=True, timeout=8)
        return rm.returncode == 0
    except Exception:
        return False

def on_sig(_s, _f):
    raise SystemExit(0)

for sig in (signal.SIGTERM, signal.SIGINT, signal.SIGHUP):
    signal.signal(sig, on_sig)

sys.stdout.write("ANYWHERE_WATCHDOG_READY=1\n")
sys.stdout.flush()

stdin_fd = sys.stdin.fileno()
buf = b""
try:
    while True:
        wait_to = 0.5
        if deadline is not None:
            rem = deadline - time.monotonic()
            if rem <= 0:
                break
            wait_to = min(wait_to, rem)
        ready, _, _ = select.select([stdin_fd], [], [], max(0.05, wait_to))
        if stdin_fd in ready:
            chunk = os.read(stdin_fd, 4096)
            if not chunk:
                break
            buf += chunk
            while b"\n" in buf:
                line, buf = buf.split(b"\n", 1)
                txt = line.decode("utf-8", errors="replace").strip()
                if txt.startswith("ARM "):
                    parts = txt[4:].strip().split(None, 1)
                    if parts and parts[0]:
                        armed_alias = parts[0]
                        armed_owner = parts[1].strip() if len(parts) > 1 else None
                        sys.stdout.write(f"ANYWHERE_ARMED={armed_alias}\n")
                        sys.stdout.flush()
                elif txt == "DISARM":
                    armed_alias = None
                    armed_owner = None
                elif txt == "STOP":
                    raise SystemExit(0)
except SystemExit:
    pass
finally:
    ok = cleanup_alias()
    if ok is not None:
        sys.stdout.write(f"ANYWHERE_WATCHDOG_CLEANED={1 if ok else 0}\n")
        sys.stdout.flush()
"""

NESTED_SUPERVISOR_PY = r"""
import base64, os, re, select, shlex, signal, subprocess, sys, time
dest_host, dest_port, mid_port, ttl_sec, w_b64 = sys.argv[1], sys.argv[2], int(sys.argv[3]), int(sys.argv[4]), sys.argv[5]
remote_cmd = (
    'PATH="$PATH:/opt/homebrew/bin:/usr/local/bin:$HOME/.local/bin" '
    f'python3 -B -u -c "import base64;exec(base64.b64decode(\'{w_b64}\'))" {ttl_sec}'
)
argv = [
    "ssh", "-T", "-o", "BatchMode=yes", "-o", "ExitOnForwardFailure=yes",
    "-o", "ServerAliveInterval=15", "-o", "ServerAliveCountMax=3",
    "-o", "StrictHostKeyChecking=accept-new", "-o", "ForwardAgent=no",
    "-R", f"127.0.0.1:0:127.0.0.1:{mid_port}",
]
if dest_port and dest_port != "22":
    argv += ["-p", dest_port]
argv += [dest_host, remote_cmd]
p = subprocess.Popen(argv, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, bufsize=0)

def on_sig(_s, _f):
    raise SystemExit(0)

for sig in (signal.SIGTERM, signal.SIGINT, signal.SIGHUP):
    signal.signal(sig, on_sig)

port_re = re.compile(r"Allocated port (\d+) for remote forward", re.IGNORECASE)
in_fd, out_fd, err_fd = sys.stdin.fileno(), p.stdout.fileno(), p.stderr.fileno()
err_buf = b""
reported = False
try:
    while p.poll() is None:
        r, _, _ = select.select([in_fd, out_fd, err_fd], [], [], 0.4)
        if err_fd in r:
            d = os.read(err_fd, 4096)
            if d:
                err_buf += d
                if not reported:
                    m = port_re.search(err_buf.decode("utf-8", errors="replace"))
                    if m:
                        reported = True
                        sys.stdout.write(f"ANYWHERE_REMOTE_PORT={m.group(1)}\n")
                        sys.stdout.flush()
        if out_fd in r:
            d = os.read(out_fd, 4096)
            if not d:
                break
            os.write(sys.stdout.fileno(), d)
        if in_fd in r:
            d = os.read(in_fd, 4096)
            if not d:
                break
            if p.stdin:
                p.stdin.write(d)
                p.stdin.flush()
except SystemExit:
    pass
finally:
    try:
        if p.stdin and not p.stdin.closed:
            p.stdin.close()
    except OSError:
        pass
    # Wait generously for inner consumer watchdog cleanup ack before terminating
    deadline = time.monotonic() + 8.5
    while p.poll() is None and time.monotonic() < deadline:
        r, _, _ = select.select([out_fd], [], [], 0.25)
        if out_fd in r:
            d = os.read(out_fd, 4096)
            if not d:
                break
            os.write(sys.stdout.fileno(), d)
    if p.poll() is None:
        p.terminate()
        try:
            p.wait(timeout=1.5)
        except subprocess.TimeoutExpired:
            p.kill()
"""


def find_hc_bin():
    p = shutil.which("hc")
    if p:
        return p
    for c in (os.path.expanduser("~/.local/bin/hc"), "/opt/homebrew/bin/hc", "/usr/local/bin/hc"):
        if os.path.isfile(c) and os.access(c, os.X_OK):
            return c
    raise RuntimeError("hc not found in PATH or ~/.local/bin")


def hc_json(args, timeout=10.0):
    res = subprocess.run([find_hc_bin()] + args, capture_output=True, text=True, timeout=timeout)
    if res.returncode != 0:
        err = (res.stderr or res.stdout or "").strip().splitlines()
        raise RuntimeError(err[0][:180] if err else f"hc exited {res.returncode}")
    return json.loads(res.stdout or "{}")


def read_local_core_id():
    try:
        return str((hc_json(["server", "status", "--json"], timeout=5.0).get("core") or {}).get("id") or "")
    except Exception:
        return ""


def parse_ssh_target(raw):
    s = (raw or "").strip()
    if s.startswith("ssh://"):
        u = urllib.parse.urlparse(s)
        host = u.hostname or ""
        user = f"{u.username}@" if u.username else ""
        return f"{user}{host}", str(u.port or 22)
    if ":" in s and not s.startswith("[") and s.count(":") == 1:
        h, p = s.rsplit(":", 1)
        if p.isdigit():
            return h, p
    return s, "22"


def parse_via_jump(target):
    raw = (target or "").strip()
    if raw.startswith("anytime-via "):
        parts = raw.split()
        if len(parts) >= 3:
            return parts[1], parts[2]
    if "relay-ssh.sh" in raw:
        quoted = re.findall(r"'([^']+)'", raw)
        if len(quoted) >= 3:
            return quoted[1], quoted[2]
    if "ssh" in raw:
        m = SSH_JUMP_RE.search(raw) or SSH_PROXYJUMP_RE.search(raw)
        if m:
            jump = m.group(1).split(",")[0]
            toks = [t for t in raw.split() if not t.startswith("-") and t != "ssh" and t != m.group(1)]
            return jump, (toks[-1] if toks else "")
    return None, None


def resolve_node_route(name, machines):
    if not name or name == "local":
        return {"kind": "local", "name": "local", "coreId": read_local_core_id() or None}
    by_name = {m.get("name"): m for m in machines if isinstance(m, dict) and m.get("name")}
    m = by_name.get(name)
    if not m:
        raise ValueError(f"未找到节点 {name}")
    target = (m.get("target") or "").strip()
    if not m.get("via"):
        host, port = parse_ssh_target(target)
        return {
            "kind": "direct",
            "name": name,
            "coreId": m.get("id"),
            "host": host,
            "port": port,
            "target": target,
        }
    jump_hint, dest_hint = parse_via_jump(target)
    if not jump_hint or not dest_hint:
        raise ValueError(f"节点 {name} 的 --via 路径不受支持")
    jump_m = by_name.get(jump_hint)
    if not jump_m:
        for cand in machines:
            if not cand.get("via") and (cand.get("target") == jump_hint or cand.get("host") == jump_hint):
                jump_m = cand
                break
    j_target = (jump_m.get("target") if jump_m else jump_hint) or jump_hint
    j_host, j_port = parse_ssh_target(j_target)
    d_host, d_port = parse_ssh_target(dest_hint)
    return {
        "kind": "nested",
        "name": name,
        "coreId": m.get("id"),
        "jumpName": jump_m.get("name") if jump_m else jump_hint,
        "jumpCoreId": jump_m.get("id") if jump_m else None,
        "jumpHost": j_host,
        "jumpPort": j_port,
        "host": d_host,
        "port": d_port,
    }


def wait_for_pattern(proc, streams, pattern, timeout_sec):
    deadline = time.monotonic() + timeout_sec
    bufs = {s.fileno(): "" for s in streams if s is not None}
    fds = list(bufs.keys())
    while time.monotonic() < deadline:
        if proc.poll() is not None:
            break
        r, _, _ = select.select(fds, [], [], min(0.25, max(0.05, deadline - time.monotonic())))
        for fd in r:
            chunk = os.read(fd, 4096)
            if not chunk:
                continue
            bufs[fd] += chunk.decode("utf-8", errors="replace")
            m = pattern.search(bufs[fd])
            if m:
                return m, "\n".join(bufs.values())
    raise TimeoutError(" | ".join(v.strip()[-180:] for v in bufs.values() if v.strip()) or "timeout")


def terminate_proc(proc, grace=1.2):
    if not proc or proc.poll() is not None:
        return
    try:
        proc.terminate()
        proc.wait(timeout=grace)
    except Exception:
        try:
            proc.kill()
        except Exception:
            pass


class PeerLinkRecord:
    def __init__(self, link_id, alias, consumer_route, provider_route, ttl_sec):
        self.link_id = link_id
        self.owner_tag = f"ANYWHERE_PEER_ID={link_id}"
        self.alias = alias
        self.consumer_route = consumer_route
        self.provider_route = provider_route
        self.token = secrets.token_urlsafe(32)
        self.state = "connecting"
        self.cleanup_state = None
        self.remote_port = 0
        self.hub_port = 0
        self.created_at_wall = time.time()
        self.expires_at_wall = (self.created_at_wall + ttl_sec) if ttl_sec > 0 else None
        self.active_sessions = 0
        self.bytes_relayed = 0
        self.auth_failures = 0
        self.server = None
        self.tunnel_proc = None
        self.mid_proc = None
        self.watchdog_armed = False
        self.remote_needs_cleanup = False
        self.cancelled = False
        self.lock = threading.Lock()
        self.session_sockets = set()

    def to_dto(self):
        with self.lock:
            return {
                "linkId": self.link_id,
                "alias": self.alias,
                "state": self.state,
                "cleanupState": self.cleanup_state,
                "remotePort": self.remote_port,
                "createdAtMs": int(self.created_at_wall * 1000),
                "expiresAtMs": int(self.expires_at_wall * 1000) if self.expires_at_wall else None,
                "activeSessions": self.active_sessions,
                "bytesRelayed": self.bytes_relayed,
                "consumer": {
                    "machine": self.consumer_route["name"],
                    "coreId": self.consumer_route.get("coreId"),
                    "jumpName": self.consumer_route.get("jumpName"),
                    "jumpCoreId": self.consumer_route.get("jumpCoreId"),
                },
                "provider": {
                    "machine": self.provider_route["name"],
                    "coreId": self.provider_route.get("coreId"),
                    "jumpName": self.provider_route.get("jumpName"),
                    "jumpCoreId": self.provider_route.get("jumpCoreId"),
                },
            }

    def teardown(self, final_state="disconnected"):
        with self.lock:
            if self.state == "disconnected" and self.cleanup_state == "removed":
                return
            self.cancelled = True
            self.state = "disconnecting"
            srv = self.server
            self.server = None
            socks = list(self.session_sockets)
            self.session_sockets.clear()
            t_proc = self.tunnel_proc
            self.tunnel_proc = None
            m_proc = self.mid_proc
            self.mid_proc = None
            needs_rm = self.remote_needs_cleanup
            armed = self.watchdog_armed

        for sk in socks:
            try:
                sk.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            try:
                sk.close()
            except OSError:
                pass
        if srv:
            try:
                srv.shutdown()
                srv.server_close()
            except Exception:
                pass

        cleaned_ok = not needs_rm
        if t_proc and t_proc.poll() is None:
            try:
                if t_proc.stdin and not t_proc.stdin.closed:
                    if armed:
                        t_proc.stdin.write(b"STOP\n")
                        t_proc.stdin.flush()
                    t_proc.stdin.close()
            except OSError:
                pass
            if needs_rm and t_proc.stdout:
                try:
                    m, _ = wait_for_pattern(
                        t_proc, [t_proc.stdout], re.compile(r"ANYWHERE_WATCHDOG_CLEANED=([01])"), CLEANUP_WAIT_SEC
                    )
                    cleaned_ok = m.group(1) == "1"
                except Exception:
                    cleaned_ok = False
            terminate_proc(t_proc, grace=1.0)
        terminate_proc(m_proc, grace=1.0)

        # Fallback explicit hc exec removal if watchdog ack wasn't received
        if needs_rm and not cleaned_ok:
            cleaned_ok = self._fallback_remote_remove()

        with self.lock:
            self.state = final_state
            self.active_sessions = 0
            self.cleanup_state = "removed" if cleaned_ok else "unconfirmed"

    def _fallback_remote_remove(self):
        try:
            py = (
                "import json, os, shutil, subprocess, sys; "
                "a, tag = sys.argv[1], sys.argv[2]; "
                "hc = shutil.which('hc') or os.path.expanduser('~/.local/bin/hc'); "
                "ls = subprocess.run([hc, 'machine', 'ls', '--json'], capture_output=True, text=True, timeout=8); "
                "items = json.loads(ls.stdout or '{}').get('machines') or [] if ls.returncode == 0 else []; "
                "ent = next((m for m in items if isinstance(m, dict) and m.get('name') == a), None); "
                "sys.exit(0) if ent is None else None; "
                "sys.exit(0) if tag not in str(ent.get('target') or '') else None; "
                "rm = subprocess.run([hc, 'machine', 'rm', a, '--json'], capture_output=True, text=True, timeout=8); "
                "sys.exit(rm.returncode)"
            )
            sh = (
                'PATH="$PATH:/opt/homebrew/bin:/usr/local/bin:$HOME/.local/bin" '
                f"python3 -c {shlex.quote(py)} {shlex.quote(self.alias)} {shlex.quote(self.owner_tag)}"
            )
            res = subprocess.run(
                [find_hc_bin(), "exec", "--on", self.consumer_route["name"], "--timeout", "12", "/bin/sh", "-c", sh],
                capture_output=True,
                text=True,
                timeout=14,
            )
            return res.returncode == 0
        except Exception:
            return False


class PeerTcpServer(socketserver.ThreadingMixIn, socketserver.TCPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self, rec):
        self.rec = rec
        super().__init__(("127.0.0.1", 0), PeerBridgeHandler)
        rec.server = self
        rec.hub_port = self.server_address[1]


class PeerBridgeHandler(socketserver.BaseRequestHandler):
    def handle(self):
        rec = self.server.rec
        sock = self.request
        with rec.lock:
            if rec.cancelled or len(rec.session_sockets) >= MAX_CONCURRENT_SESSIONS:
                return
            rec.session_sockets.add(sock)
            rec.active_sessions = len(rec.session_sockets)
        proc = None
        try:
            sock.settimeout(HANDSHAKE_TIMEOUT_SEC)
            buf = b""
            deadline = time.monotonic() + HANDSHAKE_TIMEOUT_SEC
            while b"\n" not in buf and len(buf) < 256:
                rem = deadline - time.monotonic()
                if rem <= 0:
                    break
                sock.settimeout(rem)
                c = sock.recv(256 - len(buf))
                if not c:
                    return
                buf += c
            if b"\n" not in buf:
                return
            line, extra = buf.split(b"\n", 1)
            ok = False
            try:
                s = line.decode("ascii")
                if s.startswith("ANYWHERE_HC_AUTH "):
                    ok = hmac.compare_digest(s[17:].strip().encode("ascii"), rec.token.encode("ascii"))
            except UnicodeDecodeError:
                ok = False
            if not ok:
                try:
                    sock.sendall(b"NO\n")
                except OSError:
                    pass
                revoke = False
                with rec.lock:
                    rec.auth_failures += 1
                    revoke = rec.auth_failures >= MAX_AUTH_FAILURES
                if revoke:
                    threading.Thread(target=rec.teardown, daemon=True).start()
                return
            with rec.lock:
                rec.auth_failures = 0
                if rec.cancelled:
                    return
            argv = self._provider_connect_argv(rec.provider_route)
            proc = subprocess.Popen(argv, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, bufsize=0)
            sock.settimeout(None)
            sock.sendall(b"OK\n")
            if extra and proc.stdin:
                proc.stdin.write(extra)
                proc.stdin.flush()
            s_fd, p_out = sock.fileno(), proc.stdout.fileno()
            while not rec.cancelled:
                r, _, _ = select.select([s_fd, p_out], [], [], 15.0)
                if s_fd in r:
                    d = sock.recv(32768)
                    if not d:
                        break
                    proc.stdin.write(d)
                    proc.stdin.flush()
                    with rec.lock:
                        rec.bytes_relayed += len(d)
                if p_out in r:
                    d = os.read(p_out, 32768)
                    if not d:
                        break
                    sock.sendall(d)
                    with rec.lock:
                        rec.bytes_relayed += len(d)
        except Exception:
            pass
        finally:
            terminate_proc(proc, grace=0.5)
            with rec.lock:
                rec.session_sockets.discard(sock)
                rec.active_sessions = len(rec.session_sockets)

    @staticmethod
    def _provider_connect_argv(route):
        hc_bin = find_hc_bin()
        if route["kind"] == "local":
            return [hc_bin, "connect"]
        remote_hc = 'p=$(command -v hc 2>/dev/null) || p="$HOME/.local/bin/hc"; exec "$p" connect'
        if route["kind"] == "direct":
            argv = ["ssh", "-T", "-o", "BatchMode=yes", "-o", "ForwardAgent=no", "-o", "StrictHostKeyChecking=accept-new"]
            if route.get("port") and route["port"] != "22":
                argv += ["-p", route["port"]]
            return argv + [route["host"], remote_hc]
        jump_spec = f"{route['jumpHost']}:{route['jumpPort']}" if route.get("jumpPort") and route["jumpPort"] != "22" else route["jumpHost"]
        argv = ["ssh", "-T", "-J", jump_spec, "-o", "BatchMode=yes", "-o", "ForwardAgent=no", "-o", "StrictHostKeyChecking=accept-new"]
        if route.get("port") and route["port"] != "22":
            argv += ["-p", route["port"]]
        return argv + [route["host"], remote_hc]


class PeerHubDaemon:
    def __init__(self):
        self.links = {}
        self.req_cache = {}
        self.lock = threading.Lock()
        self.last_active = time.monotonic()
        self.running = True

    def live_links(self):
        with self.lock:
            return [r for r in self.links.values() if r.state in ("active", "connecting")]

    def handle_rpc(self, req):
        self.last_active = time.monotonic()
        cmd = req.get("cmd")
        if cmd == "list":
            with self.lock:
                items = [r.to_dto() for r in self.links.values() if r.state in ("active", "connecting")]
            return {"ok": True, "running": True, "links": items}
        if cmd == "connect":
            return self.cmd_connect(req)
        if cmd == "disconnect":
            return self.cmd_disconnect(req.get("linkId"))
        if cmd == "disconnect-all":
            return self.cmd_disconnect_all()
        return {"ok": False, "error": f"unknown cmd: {cmd}"}

    def cmd_connect(self, req):
        req_id = str(req.get("clientReqId") or "").strip()
        if req_id:
            with self.lock:
                prev_id = self.req_cache.get(req_id)
                if prev_id and prev_id in self.links:
                    return {"ok": True, "link": self.links[prev_id].to_dto()}

        consumer = str(req.get("consumer") or "").strip()
        provider = str(req.get("provider") or "local").strip() or "local"
        alias = str(req.get("alias") or "").strip()
        ttl_sec = int(req.get("ttlSec") or 0)
        if ttl_sec < 0 or ttl_sec > 86400:
            return {"ok": False, "error": "TTL 超出允许范围"}
        if not consumer or consumer == "local" or consumer == provider:
            return {"ok": False, "error": "无效的消费端或提供端节点"}
        if not alias:
            alias = "hub" if provider == "local" else provider
        if not HC_NAME_RE.match(alias):
            return {"ok": False, "error": f"非法 HC 别名: {alias}"}

        machines = hc_json(["machine", "ls", "--json"], timeout=8.0).get("machines") or []
        c_route = resolve_node_route(consumer, machines)
        p_route = resolve_node_route(provider, machines)

        with self.lock:
            for existing in self.links.values():
                if existing.state in ("active", "connecting") and existing.consumer_route["name"] == consumer and existing.provider_route["name"] == provider:
                    return {"ok": True, "link": existing.to_dto()}

        link_id = f"aw-{secrets.token_hex(6)}"
        rec = PeerLinkRecord(link_id, alias, c_route, p_route, ttl_sec)
        with self.lock:
            self.links[link_id] = rec
            if req_id:
                self.req_cache[req_id] = link_id
        try:
            srv = PeerTcpServer(rec)
            threading.Thread(target=srv.serve_forever, daemon=True).start()
            rec.remote_port = self._start_reverse_tunnel(rec, ttl_sec)
            self._register_on_consumer(rec)
            with rec.lock:
                if rec.cancelled:
                    raise RuntimeError("链路在建立期间被取消")
                rec.state = "active"
            return {"ok": True, "link": rec.to_dto()}
        except Exception as exc:
            rec.teardown("disconnected")
            return {"ok": False, "error": str(exc)[:240]}

    def _start_reverse_tunnel(self, rec, ttl_sec):
        w_b64 = base64.b64encode(CONSUMER_WATCHDOG_PY.strip().encode("utf-8")).decode("ascii")
        c = rec.consumer_route
        if c["kind"] == "direct":
            remote_cmd = (
                'PATH="$PATH:/opt/homebrew/bin:/usr/local/bin:$HOME/.local/bin" '
                f'python3 -B -u -c "import base64;exec(base64.b64decode(\'{w_b64}\'))" {ttl_sec}'
            )
            argv = [
                "ssh", "-T", "-o", "BatchMode=yes", "-o", "ExitOnForwardFailure=yes",
                "-o", "ServerAliveInterval=15", "-o", "ServerAliveCountMax=3",
                "-o", "StrictHostKeyChecking=accept-new", "-o", "ForwardAgent=no",
                "-R", f"127.0.0.1:0:127.0.0.1:{rec.hub_port}",
            ]
            if c.get("port") and c["port"] != "22":
                argv += ["-p", c["port"]]
            argv += [c["host"], remote_cmd]
            p = subprocess.Popen(argv, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, bufsize=0)
            rec.tunnel_proc = p
            m, _ = wait_for_pattern(p, [p.stderr, p.stdout], re.compile(r"Allocated port (\d+) for remote forward", re.IGNORECASE), SSH_ALLOC_TIMEOUT_SEC)
            wait_for_pattern(p, [p.stdout], re.compile(r"ANYWHERE_WATCHDOG_READY=1"), 8.0)
            return int(m.group(1))

        # 2-hop nested SSH -R via jump host B -> consumer C
        mid_argv = [
            "ssh", "-N", "-T", "-o", "BatchMode=yes", "-o", "ExitOnForwardFailure=yes",
            "-o", "ServerAliveInterval=15", "-o", "ServerAliveCountMax=3",
            "-o", "StrictHostKeyChecking=accept-new", "-o", "ForwardAgent=no",
            "-R", f"127.0.0.1:0:127.0.0.1:{rec.hub_port}",
        ]
        if c.get("jumpPort") and c["jumpPort"] != "22":
            mid_argv += ["-p", c["jumpPort"]]
        mid_argv.append(c["jumpHost"])
        mid_p = subprocess.Popen(mid_argv, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE, bufsize=0)
        rec.mid_proc = mid_p
        m_mid, _ = wait_for_pattern(mid_p, [mid_p.stderr], re.compile(r"Allocated port (\d+) for remote forward", re.IGNORECASE), SSH_ALLOC_TIMEOUT_SEC)
        mid_port = int(m_mid.group(1))

        sup_b64 = base64.b64encode(NESTED_SUPERVISOR_PY.strip().encode("utf-8")).decode("ascii")
        sup_cmd = (
            'PATH="$PATH:/opt/homebrew/bin:/usr/local/bin:$HOME/.local/bin" '
            f'python3 -B -u -c "import base64;exec(base64.b64decode(\'{sup_b64}\'))" '
            f"{shlex.quote(c['host'])} {shlex.quote(c.get('port') or '22')} {mid_port} {ttl_sec} {w_b64}"
        )
        sup_argv = [
            "ssh", "-T", "-o", "BatchMode=yes", "-o", "ServerAliveInterval=15",
            "-o", "ServerAliveCountMax=3", "-o", "StrictHostKeyChecking=accept-new",
            "-o", "ForwardAgent=no",
        ]
        if c.get("jumpPort") and c["jumpPort"] != "22":
            sup_argv += ["-p", c["jumpPort"]]
        sup_argv += [c["jumpHost"], sup_cmd]
        sup_p = subprocess.Popen(sup_argv, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, bufsize=0)
        rec.tunnel_proc = sup_p
        m_rem, _ = wait_for_pattern(sup_p, [sup_p.stdout, sup_p.stderr], re.compile(r"ANYWHERE_REMOTE_PORT=(\d+)"), SSH_ALLOC_TIMEOUT_SEC)
        wait_for_pattern(sup_p, [sup_p.stdout], re.compile(r"ANYWHERE_WATCHDOG_READY=1"), 8.0)
        return int(m_rem.group(1))

    def _register_on_consumer(self, rec):
        b64_bridge = base64.b64encode(REMOTE_VIA_BRIDGE_PY.strip().encode("utf-8")).decode("ascii")
        raw_hub = re.sub(r"[^A-Za-z0-9._-]", "", read_local_core_id())[:64]
        hub_part = f"ANYWHERE_PEER_HUB={raw_hub} " if raw_hub else ""
        raw_via = re.sub(r"[^A-Za-z0-9._-]", "", str(rec.consumer_route.get("jumpCoreId") or ""))[:64]
        via_part = f"ANYWHERE_PEER_VIA={raw_via} " if raw_via else ""
        exp_tag = int(rec.expires_at_wall) if rec.expires_at_wall else 0
        via_cmd = (
            f"{rec.owner_tag} {hub_part}{via_part}ANYWHERE_PEER_EXP={exp_tag} "
            'PATH="$PATH:/opt/homebrew/bin:/usr/local/bin:$HOME/.local/bin" '
            f'python3 -B -u -c "import base64;exec(base64.b64decode(\'{b64_bridge}\'))" '
            f"{rec.remote_port} {shlex.quote(rec.token)}"
        )
        # Arm watchdog and wait for explicit `ANYWHERE_ARMED=` ack BEFORE adding machine!
        with rec.lock:
            rec.remote_needs_cleanup = True
            t_proc = rec.tunnel_proc
        if not t_proc or not t_proc.stdin or t_proc.stdin.closed:
            raise RuntimeError("远端看门狗未就绪")
        t_proc.stdin.write(f"ARM {rec.alias} {rec.owner_tag}\n".encode("utf-8"))
        t_proc.stdin.flush()
        wait_for_pattern(t_proc, [t_proc.stdout], re.compile(rf"ANYWHERE_ARMED={re.escape(rec.alias)}"), ARM_ACK_TIMEOUT_SEC)
        with rec.lock:
            rec.watchdog_armed = True

        # Omit `--temp` so native `hc` & Herdr GUI sync spaces cleanly on the reverse machine!
        add_sh = (
            'p=$(command -v hc 2>/dev/null) || p="$HOME/.local/bin/hc"; '
            '[ -x "$p" ] || { echo "hc not found" >&2; exit 127; }; '
            f'"$p" machine add --name {shlex.quote(rec.alias)} --via {shlex.quote(via_cmd)} --json'
        )
        res = subprocess.run(
            [find_hc_bin(), "exec", "--on", rec.consumer_route["name"], "--timeout", "18", "/bin/sh", "-c", add_sh],
            capture_output=True,
            text=True,
            timeout=22,
        )
        if res.returncode != 0:
            err = (res.stderr or res.stdout or "").replace(rec.token, "[REDACTED]").strip()[:220]
            raise RuntimeError(f"远端注册失败: {err or res.returncode}")

    def cmd_disconnect(self, link_id):
        with self.lock:
            rec = self.links.get(link_id)
        if not rec:
            return {"ok": True, "link": None}
        rec.teardown("disconnected")
        return {"ok": True, "link": rec.to_dto()}

    def cmd_disconnect_all(self):
        with self.lock:
            targets = [r for r in self.links.values() if r.state in ("active", "connecting")]
        out = []
        for r in targets:
            r.teardown("disconnected")
            out.append(r.to_dto())
        return {"ok": True, "links": out}

    def patrol_loop(self):
        while self.running:
            time.sleep(2.0)
            now = time.time()
            live = self.live_links()
            for r in live:
                expired = r.expires_at_wall is not None and now >= r.expires_at_wall
                tunnel_dead = r.state == "active" and (
                    (r.tunnel_proc is not None and r.tunnel_proc.poll() is not None)
                    or (r.mid_proc is not None and r.mid_proc.poll() is not None)
                )
                if expired or tunnel_dead:
                    threading.Thread(target=r.teardown, daemon=True).start()
            if live:
                self.last_active = time.monotonic()
            elif (time.monotonic() - self.last_active) >= IDLE_EXIT_SEC:
                self.running = False
                return


def ensure_cache_dir():
    os.makedirs(CACHE_DIR, mode=0o700, exist_ok=True)
    try:
        os.chmod(CACHE_DIR, 0o700)
    except OSError:
        pass


def send_unix_rpc(payload, timeout=55.0):
    st = os.lstat(SOCK_PATH)
    if not stat.S_ISSOCK(st.st_mode):
        raise RuntimeError("invalid socket path")
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.settimeout(timeout)
    try:
        s.connect(SOCK_PATH)
        s.sendall((json.dumps(payload) + "\n").encode("utf-8"))
        buf = b""
        while b"\n" not in buf and len(buf) < 1048576:
            c = s.recv(65536)
            if not c:
                break
            buf += c
        return json.loads(buf.decode("utf-8", errors="replace").strip() or "{}")
    finally:
        s.close()


def run_daemon_forever():
    ensure_cache_dir()
    lock_fd = open(LOCK_PATH, "w")
    try:
        fcntl.flock(lock_fd.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
    except OSError:
        sys.exit(0)
    try:
        if os.path.exists(SOCK_PATH):
            os.unlink(SOCK_PATH)
    except OSError:
        pass
    with open(PID_PATH, "w") as pf:
        pf.write(str(os.getpid()))

    daemon = PeerHubDaemon()
    srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    old_umask = os.umask(0o177)
    try:
        srv.bind(SOCK_PATH)
    finally:
        os.umask(old_umask)
    srv.listen(16)
    srv.settimeout(1.0)

    def on_sig(_s, _f):
        daemon.running = False

    for sig in (signal.SIGTERM, signal.SIGINT):
        signal.signal(sig, on_sig)

    threading.Thread(target=daemon.patrol_loop, daemon=True).start()

    def serve_conn(conn):
        try:
            conn.settimeout(60.0)
            buf = b""
            while b"\n" not in buf and len(buf) < 131072:
                c = conn.recv(16384)
                if not c:
                    break
                buf += c
            if buf:
                req = json.loads(buf.decode("utf-8", errors="replace").strip())
                resp = daemon.handle_rpc(req)
                conn.sendall((json.dumps(resp, ensure_ascii=False) + "\n").encode("utf-8"))
        except Exception as exc:
            try:
                conn.sendall((json.dumps({"ok": False, "error": str(exc)[:200]}) + "\n").encode("utf-8"))
            except OSError:
                pass
        finally:
            conn.close()

    try:
        while daemon.running:
            try:
                conn, _ = srv.accept()
                threading.Thread(target=serve_conn, args=(conn,), daemon=True).start()
            except socket.timeout:
                continue
    finally:
        daemon.cmd_disconnect_all()
        srv.close()
        for path in (SOCK_PATH, PID_PATH):
            try:
                os.unlink(path)
            except OSError:
                pass
        lock_fd.close()


def spawn_daemon_in_memory():
    pid = os.fork()
    if pid > 0:
        deadline = time.monotonic() + 4.0
        while time.monotonic() < deadline:
            if os.path.exists(SOCK_PATH):
                try:
                    send_unix_rpc({"cmd": "list"}, timeout=1.5)
                    return
                except Exception:
                    pass
            time.sleep(0.08)
        raise RuntimeError("peer hub daemon failed to start")
    os.setsid()
    pid2 = os.fork()
    if pid2 > 0:
        os._exit(0)
    devnull = os.open(os.devnull, os.O_RDWR)
    for fd in (0, 1, 2):
        try:
            os.dup2(devnull, fd)
        except OSError:
            pass
    if devnull > 2:
        os.close(devnull)
    run_daemon_forever()
    os._exit(0)


def main():
    args = sys.argv[1:]
    cmd = args[0] if args else "list"
    if cmd == "list":
        try:
            print(json.dumps(send_unix_rpc({"cmd": "list"}, timeout=4.0), ensure_ascii=False))
        except Exception:
            print(json.dumps({"ok": True, "running": False, "links": []}))
        return
    if cmd == "disconnect":
        link_id = args[1] if len(args) > 1 else ""
        try:
            print(json.dumps(send_unix_rpc({"cmd": "disconnect", "linkId": link_id}, timeout=25.0), ensure_ascii=False))
        except Exception:
            print(json.dumps({"ok": True, "link": None}))
        return
    if cmd == "disconnect-all":
        try:
            print(json.dumps(send_unix_rpc({"cmd": "disconnect-all"}, timeout=30.0), ensure_ascii=False))
        except Exception:
            print(json.dumps({"ok": True, "links": []}))
        return
    if cmd == "connect":
        raw_req = base64.b64decode(args[1]).decode("utf-8") if len(args) > 1 else "{}"
        req = json.loads(raw_req)
        req["cmd"] = "connect"
        try:
            resp = send_unix_rpc(req, timeout=55.0)
        except (FileNotFoundError, ConnectionRefusedError, OSError):
            spawn_daemon_in_memory()
            resp = send_unix_rpc(req, timeout=55.0)
        print(json.dumps(resp, ensure_ascii=False))
        return
    print(json.dumps({"ok": False, "error": f"unknown command: {cmd}"}))


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        print(json.dumps({"ok": False, "error": str(exc)[:240]}, ensure_ascii=False))
        sys.exit(1)
