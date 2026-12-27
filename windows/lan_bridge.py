"""
Local HTTP + UDP Discovery Bridge for:
  1) Android App -> Windows App / SketchUp real-time measurement push (port 47835)
  2) SketchUp 2025 Ruby Extension <-> Windows App real-time sync (port 47835)
  3) UDP Auto-Discovery so Android finds this PC in 1 click (port 47836)
"""
import json
import socket
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Callable, Dict, List, Optional

HTTP_PORT = 47835
UDP_DISCOVERY_PORT = 47836


def get_local_lan_ip() -> str:
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except Exception:
        return "127.0.0.1"


class LanBridgeServer:
    def __init__(
        self,
        on_remote_measure: Callable[[int, str, str, bool], None],
        on_remote_command: Callable[[str], bool],
        get_state_snapshot: Callable[[], Dict[str, Any]],
    ):
        self.on_remote_measure = on_remote_measure
        self.on_remote_command = on_remote_command
        self.get_state_snapshot = get_state_snapshot

        self._http: Optional[ThreadingHTTPServer] = None
        self._http_thread: Optional[threading.Thread] = None
        self._udp_sock: Optional[socket.socket] = None
        self._udp_thread: Optional[threading.Thread] = None
        self._stop = threading.Event()

    def start(self):
        self._stop.clear()
        bridge = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, format, *args):
                pass  # silence console spam

            def _send_json(self, code: int, obj: Any):
                body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
                self.send_response(code)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Access-Control-Allow-Origin", "*")
                self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
                self.send_header("Access-Control-Allow-Headers", "Content-Type")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def do_OPTIONS(self):
                self._send_json(200, {"ok": True})

            def do_GET(self):
                if self.path.startswith("/api/ping") or self.path.startswith("/api/status"):
                    snap = bridge.get_state_snapshot()
                    self._send_json(200, snap)
                elif self.path.startswith("/api/latest"):
                    snap = bridge.get_state_snapshot()
                    self._send_json(200, snap)
                else:
                    self._send_json(404, {"ok": False, "error": "not_found"})

            def do_POST(self):
                length = int(self.headers.get("Content-Length", "0") or "0")
                raw = self.rfile.read(length) if length > 0 else b"{}"
                try:
                    payload = json.loads(raw.decode("utf-8"))
                except Exception:
                    self._send_json(400, {"ok": False, "error": "invalid_json"})
                    return

                if self.path.startswith("/api/measure"):
                    mm = payload.get("mm")
                    if mm is None:
                        self._send_json(400, {"ok": False, "error": "missing_mm"})
                        return
                    try:
                        mm_int = int(round(float(mm)))
                    except Exception:
                        self._send_json(400, {"ok": False, "error": "bad_mm"})
                        return
                    label = str(payload.get("label", ""))
                    source = str(payload.get("source", "Android"))
                    auto_type = bool(payload.get("auto_type", True))
                    bridge.on_remote_measure(mm_int, label, source, auto_type)
                    self._send_json(200, {"ok": True, "mm": mm_int})
                elif self.path.startswith("/api/command"):
                    cmd = str(payload.get("cmd", "")).lower()
                    ok = bridge.on_remote_command(cmd)
                    self._send_json(200, {"ok": ok, "cmd": cmd})
                else:
                    self._send_json(404, {"ok": False, "error": "not_found"})

        self._http = ThreadingHTTPServer(("0.0.0.0", HTTP_PORT), Handler)
        self._http.daemon_threads = True
        self._http_thread = threading.Thread(target=self._http.serve_forever, daemon=True)
        self._http_thread.start()

        self._udp_thread = threading.Thread(target=self._udp_loop, daemon=True)
        self._udp_thread.start()

    def _udp_loop(self):
        try:
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            sock.bind(("0.0.0.0", UDP_DISCOVERY_PORT))
            sock.settimeout(1.0)
            self._udp_sock = sock
            hostname = socket.gethostname()
            while not self._stop.is_set():
                try:
                    data, addr = sock.recvfrom(512)
                except socket.timeout:
                    continue
                except Exception:
                    break
                if b"NF274S_DISCOVER" in data:
                    reply = json.dumps({
                        "app": "NF274sLaserStudio",
                        "pc": hostname,
                        "ip": get_local_lan_ip(),
                        "port": HTTP_PORT,
                    }).encode("utf-8")
                    try:
                        sock.sendto(reply, addr)
                    except Exception:
                        pass
        except Exception:
            pass

    def stop(self):
        self._stop.set()
        if self._http:
            try:
                self._http.shutdown()
                self._http.server_close()
            except Exception:
                pass
        if self._udp_sock:
            try:
                self._udp_sock.close()
            except Exception:
                pass
