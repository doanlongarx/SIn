"""
SIn — Embedded Headless BLE + VCB Injector + 3D Plan Bridge + Drive Sync Service.
Launched silently by SketchUp Ruby (`SIn/main.rb`) with `--parent-pid <PID>`.
Auto-exits cleanly when SketchUp closes.
"""
import argparse
from concurrent.futures import ThreadPoolExecutor, as_completed
import ctypes
import datetime
import hashlib
import json
import os
import queue
import re
import socket
import tempfile
import threading
import time
import urllib.request
import urllib.parse
import urllib.error
from urllib.parse import urlparse, parse_qs
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Dict, List, Optional, Tuple

from ble_nf274s import NF274SBleManager
from hotkeys_win32 import DEFAULT_SHORTCUTS, GlobalHotkeyManager
from lan_bridge import HTTP_PORT, UDP_DISCOVERY_PORT, get_local_lan_ip
from project_store import SInProjectStore
from sketchup_injector import (
    focus_sketchup_window,
    format_dimension,
    get_foreground_process_info,
    is_sketchup_focused,
    is_sketchup_running,
    send_unicode_string,
)

APP_NAME = "SIn"
APP_VERSION = "4.2.1"
DEFAULT_GITHUB_REPO = "doanlongarx/SIn"

CONFIG_DIR = os.path.join(os.environ.get("APPDATA", os.path.expanduser("~")), "SInLaser")
CONFIG_PATH = os.path.join(CONFIG_DIR, "config.json")
LOCAL_PROJECTS_DIR = os.path.join(CONFIG_DIR, "Projects")
GDRIVE_PROJECTS_DIR = r"H:\My Drive\SIn Projects"


def safe_filename(name: str) -> str:
    cleaned = re.sub(r'[\\/:*?"<>|]+', "_", (name or "DuAn_SIn").strip())
    return cleaned[:64] or "DuAn_SIn"


def load_config() -> Dict[str, Any]:
    defaults = {
        "last_mac": "76:C1:31:50:24:B8",
        "auto_type": True,
        "sketchup_only": True,
        "unit": "mm",
        "include_suffix": False,
        "decimal_comma": False,
        "press_enter": True,
        "mode": "single",
        "offset_mm": 0,
        "voice_vi": True,
        "voice_style": "mm",
        "voice_unit": True,
        "voice_migrated_v36": False,
        "invert_basis": False,
        "github_repo": DEFAULT_GITHUB_REPO,
        "shortcuts_enabled": True,
        "shortcuts": dict(DEFAULT_SHORTCUTS),
        "auto_backup_project": True,
        "active_pc_drawing_name": "BanDo_SketchUp",
    }
    try:
        if os.path.exists(CONFIG_PATH):
            with open(CONFIG_PATH, "r", encoding="utf-8") as f:
                loaded = json.load(f)
                saved_sc = loaded.pop("shortcuts", None)
                defaults.update(loaded)
                if isinstance(saved_sc, dict):
                    merged_sc = dict(DEFAULT_SHORTCUTS)
                    for k, v in saved_sc.items():
                        merged_sc[str(k)] = str(v or "")
                    defaults["shortcuts"] = merged_sc
    except Exception:
        pass
    if not defaults.get("voice_migrated_v36"):
        defaults["voice_style"] = "mm"
        defaults["voice_unit"] = True
        defaults["voice_vi"] = True
        defaults["voice_migrated_v36"] = True
        save_config(defaults)
    return defaults


def save_config(cfg: Dict[str, Any]):
    try:
        os.makedirs(CONFIG_DIR, exist_ok=True)
        with open(CONFIG_PATH, "w", encoding="utf-8") as f:
            json.dump(cfg, f, indent=2, ensure_ascii=False)
    except Exception:
        pass


def backup_plan_to_disk_and_drive(plan: Dict[str, Any]) -> Dict[str, Any]:
    fname = safe_filename(str(plan.get("name", "MatBang_SIn"))) + ".sin.json"
    payload = json.dumps(plan, indent=2, ensure_ascii=False)
    saved_local = ""
    saved_drive = ""
    try:
        os.makedirs(LOCAL_PROJECTS_DIR, exist_ok=True)
        p = os.path.join(LOCAL_PROJECTS_DIR, fname)
        with open(p, "w", encoding="utf-8") as f:
            f.write(payload)
        saved_local = p
    except Exception:
        pass
    try:
        if os.path.isdir(r"H:\My Drive"):
            os.makedirs(GDRIVE_PROJECTS_DIR, exist_ok=True)
            gp = os.path.join(GDRIVE_PROJECTS_DIR, fname)
            with open(gp, "w", encoding="utf-8") as f:
                f.write(payload)
            saved_drive = gp
    except Exception:
        pass
    return {"local": saved_local, "gdrive": saved_drive}


def parse_semver(ver: str):
    cleaned = re.sub(r"^[^0-9]*", "", (ver or "").strip())
    parts = re.findall(r"\d+", cleaned)
    nums = [int(p) for p in parts[:3]]
    while len(nums) < 3:
        nums.append(0)
    return tuple(nums)


def is_newer_version(latest: str, current: str) -> bool:
    return parse_semver(latest) > parse_semver(current)


def github_check_release(repo: str, asset_ext: str = ".rbz") -> Dict[str, Any]:
    repo = (repo or DEFAULT_GITHUB_REPO).strip().strip("/")
    url = f"https://api.github.com/repos/{repo}/releases/latest"
    req = urllib.request.Request(
        url,
        headers={"User-Agent": f"SIn-Updater/{APP_VERSION}", "Accept": "application/vnd.github+json"},
    )
    try:
        with urllib.request.urlopen(req, timeout=8) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        tag = str(data.get("tag_name") or "").strip()
        notes = str(data.get("body") or "").strip()
        html_url = str(data.get("html_url") or f"https://github.com/{repo}/releases")
        assets = data.get("assets") or []
        chosen = None
        for a in assets:
            nm = str(a.get("name") or "")
            if nm.lower().endswith(asset_ext.lower()):
                chosen = a
                break
        return {
            "ok": True,
            "repo": repo,
            "current_version": APP_VERSION,
            "latest_version": tag.lstrip("vV") or APP_VERSION,
            "tag_name": tag,
            "has_update": is_newer_version(tag, APP_VERSION) and (chosen is not None),
            "notes": notes[:1200],
            "html_url": html_url,
            "asset_name": chosen.get("name", "") if chosen else "",
            "download_url": chosen.get("browser_download_url", "") if chosen else "",
            "asset_size": int(chosen.get("size", 0) or 0) if chosen else 0,
        }
    except urllib.error.HTTPError as e:
        msg = "Chưa có bản phát hành (Release) nào trên repo này" if e.code == 404 else f"GitHub HTTP {e.code}"
        return {"ok": False, "repo": repo, "current_version": APP_VERSION, "error": msg}
    except Exception as e:
        return {"ok": False, "repo": repo, "current_version": APP_VERSION, "error": f"Lỗi kết nối GitHub: {e}"}


_VI_DIGITS = ("không", "một", "hai", "ba", "bốn", "năm", "sáu", "bảy", "tám", "chín")


def format_vi_speech(mm: int, style: str = "mm", with_unit: bool = True) -> str:
    mm = max(0, int(round(mm)))
    if style == "mm":
        digits_spoken = " ".join(_VI_DIGITS[int(ch)] for ch in str(mm))
        return f"{digits_spoken} mi-li-mét" if with_unit else digits_spoken
    if style == "decimal":
        m = mm // 1000
        rem = mm % 1000
        if rem == 0:
            return f"{m} mét" if with_unit else str(m)
        frac = f"{rem:03d}".rstrip("0")
        return f"{m} phẩy {frac} mét" if with_unit else f"{m} phẩy {frac}"
    # natural Vietnamese tape style: e.g. 2452 -> "2 mét 45 phân 2"
    m = mm // 1000
    cm = (mm % 1000) // 10
    rem_mm = mm % 10
    parts = []
    if m > 0:
        parts.append(f"{m} mét")
    if cm > 0:
        parts.append(f"linh {cm} phân" if (m > 0 and cm < 10) else f"{cm} phân")
    if rem_mm > 0:
        if m > 0 or cm > 0:
            parts.append(str(rem_mm))
        else:
            parts.append(f"{_VI_DIGITS[rem_mm]} mi-li-mét" if with_unit else _VI_DIGITS[rem_mm])
    if not parts:
        return "không mi-li-mét" if with_unit else "không"
    return " ".join(parts)


# Clean full-sentence Northern Vietnamese Ngọc Huyền 2.0 TTS engine (ZERO word stitching!)
_NH2_MIRRORS = [
    "huan29-ngoc-huyen-tts.hf.space",
    "huan29-ngoc-huyen-tts-2.hf.space",
    "huan29-ngoc-huyen-tts-3.hf.space",
    "pipfr-ngoc-huyen-tts-4.hf.space",
    "pipfr-ngoc-huyen-tts-5.hf.space",
    "pipfx1-ngoc-huyen-tts-7.hf.space",
]
_NH2_SPEED = 1.40
_TTS_CACHE_DIR = os.path.join(CONFIG_DIR, "tts_nh2_cache")
_TTS_MEM_CACHE: Dict[str, Tuple[str, bytes]] = {}
_TTS_LOCK = threading.Lock()
_TTS_BEST_MIRROR_IDX = 0


def _call_ngoc_huyen_mirror(host: str, text: str, speed: float = _NH2_SPEED) -> bytes:
    # Ngọc Huyền 2.0 reads "mi li mét" natively as smooth full-sentence Hanoi Northern voice
    nh_text = text.replace("mi-li-mét", "mi li mét")
    payload = json.dumps({"data": [nh_text, speed]}).encode("utf-8")
    req = urllib.request.Request(
        f"https://{host}/gradio_api/call/thuyet_minh",
        data=payload,
        headers={"User-Agent": "Mozilla/5.0", "Content-Type": "application/json"},
    )
    with urllib.request.urlopen(req, timeout=4.5) as r:
        eid = json.loads(r.read().decode("utf-8")).get("event_id")
    if not eid:
        return b""
    audio_url = None
    req2 = urllib.request.Request(
        f"https://{host}/gradio_api/call/thuyet_minh/{eid}",
        headers={"User-Agent": "Mozilla/5.0"},
    )
    with urllib.request.urlopen(req2, timeout=7.5) as r2:
        for raw in r2:
            ln = raw.decode("utf-8", errors="replace").strip()
            if ln.startswith("data:"):
                raw_d = ln[5:].strip()
                if raw_d == "null":
                    continue
                try:
                    arr = json.loads(raw_d)
                    if isinstance(arr, list):
                        for item in arr:
                            if isinstance(item, dict) and item.get("url"):
                                audio_url = item["url"]
                                break
                except Exception:
                    pass
            if audio_url:
                break
    if not audio_url:
        return b""
    req3 = urllib.request.Request(audio_url, headers={"User-Agent": "Mozilla/5.0"})
    with urllib.request.urlopen(req3, timeout=6.0) as r3:
        data = r3.read()
    return data if len(data) > 1000 and data[:4] == b"RIFF" else b""


def _fetch_ngoc_huyen_hedged(text: str) -> bytes:
    """Race 2 Ngọc Huyền 2.0 mirrors in parallel so the fastest clean Northern voice wins immediately."""
    global _TTS_BEST_MIRROR_IDX
    n = len(_NH2_MIRRORS)
    with _TTS_LOCK:
        i0 = _TTS_BEST_MIRROR_IDX % n
    pair = [i0, (i0 + 1) % n]
    ex = ThreadPoolExecutor(max_workers=2)
    try:
        futs = {ex.submit(_call_ngoc_huyen_mirror, _NH2_MIRRORS[idx], text): idx for idx in pair}
        for f in as_completed(futs, timeout=7.5):
            idx = futs[f]
            try:
                wav = f.result()
                if wav:
                    with _TTS_LOCK:
                        _TTS_BEST_MIRROR_IDX = idx
                    return wav
            except Exception:
                pass
    except Exception:
        pass
    finally:
        ex.shutdown(wait=False, cancel_futures=True)
    return b""


def _cache_file_for(key: str) -> str:
    h = hashlib.sha256(f"nh2_v1|{key}".encode("utf-8")).hexdigest()[:24]
    return os.path.join(_TTS_CACHE_DIR, f"{h}.wav")


def fetch_vi_tts_audio(mm: Optional[int], style: str, with_unit: bool, raw_text: str = "") -> Tuple[str, bytes]:
    """Full-sentence Northern Vietnamese Ngọc Huyền 2.0 TTS (RAM + disk cache -> hedged mirrors -> Northern Google TTS fallback)."""
    text = (raw_text or format_vi_speech(mm or 0, style, with_unit=with_unit)).strip()[:120]
    with _TTS_LOCK:
        cached = _TTS_MEM_CACHE.get(text)
    if cached:
        return cached

    # Check persistent disk cache (0ms repeat playback!)
    cf = _cache_file_for(text)
    if os.path.isfile(cf):
        try:
            b = open(cf, "rb").read()
            if len(b) > 1000 and b[:4] == b"RIFF":
                res = ("audio/wav", b)
                with _TTS_LOCK:
                    _TTS_MEM_CACHE[text] = res
                return res
        except Exception:
            pass

    # Primary: Authentic Northern Hanoi Ngọc Huyền 2.0 full continuous sentence
    wav = _fetch_ngoc_huyen_hedged(text)
    if wav:
        try:
            os.makedirs(_TTS_CACHE_DIR, exist_ok=True)
            with open(cf, "wb") as f:
                f.write(wav)
        except Exception:
            pass
        res = ("audio/wav", wav)
        with _TTS_LOCK:
            if len(_TTS_MEM_CACHE) > 300:
                _TTS_MEM_CACHE.clear()
            _TTS_MEM_CACHE[text] = res
        return res

    # Fallback: Pure Northern Hanoi Google TTS (full continuous sentence, "mi-li-mét" prevents "dặm")
    url = "https://translate.google.com/translate_tts?ie=UTF-8&tl=vi&client=tw-ob&q=" + urllib.parse.quote(text)
    req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
    with urllib.request.urlopen(req, timeout=5) as resp:
        mp3 = resp.read()
    res = ("audio/mpeg", mp3)
    with _TTS_LOCK:
        if len(_TTS_MEM_CACHE) > 300:
            _TTS_MEM_CACHE.clear()
        _TTS_MEM_CACHE[text] = res
    return res


def _prewarm_ngoc_huyen_samples():
    try:
        for sample_u in (True, False):
            fetch_vi_tts_audio(3450, "mm", sample_u)
    except Exception:
        pass


def is_pid_alive(pid: int) -> bool:
    if pid <= 0:
        return True
    PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
    STILL_ACTIVE = 259
    k32 = ctypes.windll.kernel32
    h = k32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, pid)
    if not h:
        return False
    try:
        code = ctypes.c_ulong()
        if k32.GetExitCodeProcess(h, ctypes.byref(code)):
            return code.value == STILL_ACTIVE
        return False
    finally:
        k32.CloseHandle(h)


class SInSketchUpService:
    def __init__(self, parent_pid: int = 0):
        self.parent_pid = parent_pid
        self.cfg = load_config()
        self.lock = threading.Lock()
        self.stop_event = threading.Event()

        self.history: List[Dict[str, Any]] = []
        self.seq = 0
        self.plan_seq = 0
        self.latest_plan: Optional[Dict[str, Any]] = None
        self.pending_rect_mm: Optional[int] = None
        self.current_label = ""
        self.last_status_msg = "Đang tìm thước NF-274S..."
        self.last_log = "SIn đã sẵn sàng trong SketchUp"
        self.scanned_devices: List[Dict[str, str]] = []
        self.is_scanning = False
        self.update_state: Dict[str, Any] = {
            "downloading": False,
            "percent": 0,
            "status": "idle",
            "path": "",
            "error": "",
        }

        self.status_s1: Optional[int] = None
        self.status_s0: Optional[int] = None
        self.live_mm: Optional[int] = None
        self.live_ts: float = 0.0

        self.hotkey_seq = 0
        self.last_hotkey: Optional[Dict[str, Any]] = None
        self._sse_clients: List["queue.Queue[Dict[str, Any]]"] = []
        self._sse_lock = threading.Lock()

        self.ble = NF274SBleManager(
            on_distance=self._on_ble_distance,
            on_status=self._on_ble_status,
            on_log=self._on_ble_log,
            on_state=self._on_ble_state,
            on_live_distance=self._on_ble_live_distance,
        )
        self.store = SInProjectStore(LOCAL_PROJECTS_DIR, GDRIVE_PROJECTS_DIR)
        self.active_pc_drawing_id = ""
        self.hotkeys = GlobalHotkeyManager(
            is_target_focused_fn=is_sketchup_focused,
            on_hotkey=self._on_global_hotkey,
        )
        self.hotkeys.set_enabled(bool(self.cfg.get("shortcuts_enabled", True)))
        self.hotkeys.set_shortcuts(self.cfg.get("shortcuts") or DEFAULT_SHORTCUTS)
        self.http_server: Optional[ThreadingHTTPServer] = None
        self.udp_sock: Optional[socket.socket] = None

    def _broadcast_hotkey(self, payload: Dict[str, Any]):
        with self._sse_lock:
            dead = []
            for q in self._sse_clients:
                try:
                    q.put_nowait(payload)
                except Exception:
                    dead.append(q)
            for q in dead:
                try:
                    self._sse_clients.remove(q)
                except ValueError:
                    pass

    def _on_global_hotkey(self, action: str, combo: str, phase: str):
        handled_by_service = False
        if phase == "down":
            # Execute locked NF-274S BLE actions immediately (0ms lag, zero edits to ble_nf274s.py!)
            if action == "single_measure":
                with self.lock:
                    self.live_mm = None
                self.ble.trigger_single_measure()
                handled_by_service = True
            elif action == "laser_on":
                self.ble.send_laser_on()
                handled_by_service = True
            elif action == "laser_off":
                with self.lock:
                    self.live_mm = None
                self.ble.send_laser_off()
                handled_by_service = True
            elif action == "continuous_toggle":
                if self.ble.measure_mode == "continuous":
                    with self.lock:
                        self.live_mm = None
                    self.ble.stop_continuous()
                else:
                    with self.lock:
                        self.live_mm = None
                    self.ble.start_continuous()
                handled_by_service = True
            elif action == "take_live":
                if self.ble.measure_mode == "continuous":
                    with self.lock:
                        mm_val = self.live_mm
                        lbl = self.current_label
                    if mm_val is not None and mm_val > 0:
                        self.record_measurement(mm_val, lbl, "Lấy số đo (Live)", allow_auto_type=True)
                handled_by_service = True

        with self.lock:
            self.hotkey_seq += 1
            ev = {
                "seq": self.hotkey_seq,
                "action": action,
                "key": combo,
                "phase": phase,
                "handled": handled_by_service,
                "ts": time.time(),
            }
            if phase == "down":
                self.last_hotkey = ev
        self._broadcast_hotkey(ev)

    def _set_log(self, msg: str):
        ts = datetime.datetime.now().strftime("%H:%M:%S")
        with self.lock:
            self.last_log = f"[{ts}] {msg}"

    def _on_ble_log(self, msg: str):
        self._set_log(msg)

    def _on_ble_status(self, connected: bool, dev_name: str, msg: str):
        with self.lock:
            self.last_status_msg = msg
        self._set_log(msg)

    def _on_ble_state(self, s1: int, s0: int):
        with self.lock:
            self.status_s1 = s1
            self.status_s0 = s0

    def _on_ble_live_distance(self, mm: int, raw_hex: str):
        with self.lock:
            offset = int(self.cfg.get("offset_mm", 0) or 0)
            self.live_mm = max(0, int(round(mm)) + offset)
            self.live_ts = time.time()

    def _current_basis(self) -> str:
        if self.status_s0 is None:
            return "unknown"
        # Hardware-verified on NF27-XHXXKB: S0 bit 6 (0x40) -> 1 = Rear (ĐUÔI), 0 = Front (ĐẦU)
        bit_set = (self.status_s0 & 0x40) != 0
        if self.cfg.get("invert_basis", False):
            bit_set = not bit_set
        return "rear" if bit_set else "front"

    def _laser_is_on(self) -> bool:
        if self.ble.measure_mode in ("continuous", "single_shot"):
            return True
        if self.ble.laser_on:
            return True
        return self.status_s0 is not None and (self.status_s0 & 0x08) != 0

    def _on_ble_distance(self, mm: int, raw_hex: str):
        with self.lock:
            lbl = self.current_label
        self.record_measurement(mm, lbl, "Thước (PC BLE)", allow_auto_type=True)

    def record_measurement(self, mm: float, label: str, source: str, allow_auto_type: bool = True):
        with self.lock:
            offset = int(self.cfg.get("offset_mm", 0) or 0)
            eff_mm = max(0, int(round(mm)) + offset)
            self.seq += 1
            ts = datetime.datetime.now().strftime("%H:%M:%S")
            entry = {
                "seq": self.seq,
                "time": ts,
                "label": label or f"Lần đo #{self.seq}",
                "raw_mm": int(round(mm)),
                "mm": eff_mm,
                "cm": round(eff_mm / 10.0, 1),
                "m": round(eff_mm / 1000.0, 3),
                "source": source,
            }
            self.history.append(entry)
            if len(self.history) > 500:
                self.history = self.history[-500:]
            auto_type = bool(self.cfg.get("auto_type", True))
            auto_backup = bool(self.cfg.get("auto_backup_project", True))
            hist_copy = list(self.history)

        if allow_auto_type and auto_type:
            self.type_into_sketchup(eff_mm, force=False)

        if auto_backup:
            threading.Thread(target=self._auto_backup_pc_session, args=(hist_copy,), daemon=True).start()

    def _auto_backup_pc_session(self, hist_rows: List[Dict[str, Any]], explicit_name: Optional[str] = None, project_id: Optional[str] = None):
        try:
            pid = project_id or self.store.active_project_id
            if not self.active_pc_drawing_id:
                self.active_pc_drawing_id = f"pc-{int(time.time())}"
            dname = (explicit_name or str(self.cfg.get("active_pc_drawing_name") or "BanDo_SketchUp")).strip() or "BanDo_SketchUp"
            existing = self.store.get_drawing(self.active_pc_drawing_id)
            drawing = {
                "id": self.active_pc_drawing_id,
                "projectId": pid,
                "name": dname,
                "ceilingHeightMm": int(existing.get("ceilingHeightMm", 3000)) if existing else 3000,
                "walls": existing.get("walls", []) if existing else [],
                "beams": existing.get("beams", []) if existing else [],
                "measurements": hist_rows,
                "source": "SketchUp PC",
                "updatedAt": int(time.time() * 1000),
            }
            self.store.save_drawing(drawing)
        except Exception:
            pass

    def type_into_sketchup(self, mm: int, force: bool = False):
        with self.lock:
            su_only = bool(self.cfg.get("sketchup_only", True))
            unit = str(self.cfg.get("unit", "mm"))
            suffix = bool(self.cfg.get("include_suffix", False))
            comma = bool(self.cfg.get("decimal_comma", False))
            enter = bool(self.cfg.get("press_enter", True))
            mode = str(self.cfg.get("mode", "single"))

        if not force and su_only and not is_sketchup_focused():
            exe, _ = get_foreground_process_info()
            self._set_log(f"Nhận {mm} mm (không tự gõ vì đang ở '{exe or 'desktop'}')")
            return

        if not force and mode == "rect":
            with self.lock:
                if self.pending_rect_mm is None:
                    self.pending_rect_mm = mm
                    s1 = format_dimension(mm, unit, suffix, comma, 0)
                    self._set_log(f"Chế độ HCN: Đã lưu Dài = {s1}, hãy đo Rộng...")
                    return
                else:
                    s1 = format_dimension(self.pending_rect_mm, unit, suffix, comma, 0)
                    s2 = format_dimension(mm, unit, suffix, comma, 0)
                    self.pending_rect_mm = None
                    sep = ";" if comma else ","
                    text = f"{s1}{sep}{s2}"
        else:
            text = format_dimension(mm, unit, suffix, comma, 0)

        def _worker():
            send_unicode_string(text, press_enter=enter)
            self._set_log(f"Đã nhập VCB SketchUp: '{text}'" + (" + Enter" if enter else ""))

        threading.Thread(target=_worker, daemon=True).start()

    def start_scan(self):
        with self.lock:
            self.is_scanning = True
            self.scanned_devices = []
        self._set_log("Đang quét thước NF27-*...")

        def _done(devs):
            with self.lock:
                self.scanned_devices = [{"mac": m, "name": n} for m, n in devs]
                self.is_scanning = False
            self._set_log(f"Quét xong: tìm thấy {len(devs)} thước NF27")

        self.ble.scan_devices(_done, scan_seconds=4.0)

    def snapshot(self) -> Dict[str, Any]:
        with self.lock:
            latest = self.history[-1] if self.history else None
            return {
                "ok": True,
                "app": APP_NAME,
                "version": APP_VERSION,
                "pc": socket.gethostname(),
                "ip": get_local_lan_ip(),
                "port": HTTP_PORT,
                "ble_connected": self.ble.connected,
                "device": self.ble.device_name or self.cfg.get("last_mac", ""),
                "ble_status": self.last_status_msg,
                "basis": self._current_basis(),
                "laser_on": self._laser_is_on(),
                "measure_mode": self.ble.measure_mode,
                "single_busy": self.ble.measure_mode == "single_shot",
                "live_mm": self.live_mm,
                "status_s1": f"{self.status_s1:02X}" if self.status_s1 is not None else "",
                "status_s0": f"{self.status_s0:02X}" if self.status_s0 is not None else "",
                "is_scanning": self.is_scanning,
                "scanned_devices": list(self.scanned_devices),
                "sketchup_running": is_sketchup_running(),
                "sketchup_focused": is_sketchup_focused(),
                "gdrive_mounted": os.path.isdir(r"H:\My Drive"),
                "pending_rect_mm": self.pending_rect_mm,
                "label": self.current_label,
                "log": self.last_log,
                "config": dict(self.cfg),
                "seq": self.seq,
                "plan_seq": self.plan_seq,
                "hotkey_seq": self.hotkey_seq,
                "last_hotkey": self.last_hotkey,
                "active_project_id": self.store.active_project_id,
                "active_project_name": (self.store.projects.get(self.store.active_project_id) or {}).get("name", ""),
                "project_count": len(self.store.projects),
                "drawing_count": len(self.store.drawings),
                "latest": latest,
                "recent": self.history[-50:],
            }

    def run(self):
        svc = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, format, *args):
                pass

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
                parsed = urlparse(self.path)
                if parsed.path in ("/api/ping", "/api/latest", "/api/status"):
                    self._send_json(200, svc.snapshot())
                elif parsed.path == "/api/hotkey_stream":
                    self.send_response(200)
                    self.send_header("Content-Type", "text/event-stream; charset=utf-8")
                    self.send_header("Cache-Control", "no-cache")
                    self.send_header("Connection", "keep-alive")
                    self.send_header("Access-Control-Allow-Origin", "*")
                    self.end_headers()
                    q: "queue.Queue[Dict[str, Any]]" = queue.Queue(maxsize=64)
                    with svc._sse_lock:
                        svc._sse_clients.append(q)
                    try:
                        self.wfile.write(b": connected\n\n")
                        self.wfile.flush()
                        while not svc.stop_event.is_set():
                            try:
                                ev = q.get(timeout=12.0)
                                msg = f"data: {json.dumps(ev, ensure_ascii=False)}\n\n".encode("utf-8")
                                self.wfile.write(msg)
                                self.wfile.flush()
                            except queue.Empty:
                                self.wfile.write(b": ping\n\n")
                                self.wfile.flush()
                    except Exception:
                        pass
                    finally:
                        with svc._sse_lock:
                            try:
                                svc._sse_clients.remove(q)
                            except ValueError:
                                pass
                elif parsed.path == "/api/pending_plan":
                    with svc.lock:
                        self._send_json(200, {"ok": True, "plan_seq": svc.plan_seq, "plan": svc.latest_plan})
                elif parsed.path == "/api/projects":
                    qs = parse_qs(parsed.query)
                    if qs.get("reload", ["0"])[0] in ("1", "true"):
                        svc.store.reload_from_disk()
                    full = qs.get("full", ["0"])[0] in ("1", "true")
                    self._send_json(200, svc.store.get_workspace_payload(include_full_drawings=full))
                elif parsed.path == "/api/update/check":
                    qs = parse_qs(parsed.query)
                    repo = (qs.get("repo", [None])[0] or svc.cfg.get("github_repo") or DEFAULT_GITHUB_REPO).strip()
                    with svc.lock:
                        svc.cfg["github_repo"] = repo
                        save_config(svc.cfg)
                    res = github_check_release(repo, ".rbz")
                    self._send_json(200, res)
                elif parsed.path == "/api/update/status":
                    with svc.lock:
                        self._send_json(200, dict(svc.update_state))
                elif parsed.path == "/api/tts":
                    qs = parse_qs(parsed.query)
                    mm_val: Optional[int] = None
                    style = (qs.get("style", [None])[0] or svc.cfg.get("voice_style") or "mm")
                    if "unit" in qs:
                        with_unit = qs["unit"][0].lower() not in ("0", "false", "no")
                    else:
                        with_unit = bool(svc.cfg.get("voice_unit", True))
                    raw_text = (qs.get("text", [""])[0] or "").strip()
                    if "mm" in qs:
                        try:
                            mm_val = int(round(float(qs["mm"][0])))
                        except Exception:
                            mm_val = 0
                    elif not raw_text:
                        self._send_json(400, {"ok": False, "error": "empty_text"})
                        return
                    try:
                        ct, audio = fetch_vi_tts_audio(mm_val, style, with_unit, raw_text)
                        self.send_response(200)
                        self.send_header("Content-Type", ct)
                        self.send_header("Access-Control-Allow-Origin", "*")
                        self.send_header("Cache-Control", "no-cache")
                        self.send_header("Content-Length", str(len(audio)))
                        self.end_headers()
                        self.wfile.write(audio)
                    except Exception as e:
                        self._send_json(502, {"ok": False, "error": str(e)})
                else:
                    self._send_json(404, {"ok": False, "error": "not_found"})

            def do_POST(self):
                length = int(self.headers.get("Content-Length", "0") or "0")
                raw = self.rfile.read(length) if length > 0 else b"{}"
                try:
                    data = json.loads(raw.decode("utf-8"))
                except Exception:
                    data = {}

                if self.path.startswith("/api/measure"):
                    mm = data.get("mm")
                    if mm is None:
                        self._send_json(400, {"ok": False, "error": "missing_mm"})
                        return
                    lbl = str(data.get("label", ""))
                    src = str(data.get("source", "SIn Android"))
                    auto_type = bool(data.get("auto_type", True))
                    svc.record_measurement(float(mm), lbl, src, allow_auto_type=auto_type)
                    self._send_json(200, {"ok": True, "mm": int(round(float(mm)))})

                elif self.path.startswith("/api/import_plan"):
                    # Full 3D/2D floorplan pushed from SIn Android -> SketchUp!
                    if not isinstance(data, dict) or "walls" not in data:
                        self._send_json(400, {"ok": False, "error": "invalid_plan"})
                        return
                    res_save = svc.store.save_drawing(data)
                    with svc.lock:
                        svc.plan_seq += 1
                        svc.latest_plan = data
                        pseq = svc.plan_seq
                    svc._set_log(f"Nhận mặt bằng '{data.get('name', 'SIn')}' (Dự án: {res_save['drawing'].get('projectName', '')})")
                    self._send_json(200, {"ok": True, "plan_seq": pseq, "saved": res_save.get("saved", {})})

                elif self.path.startswith("/api/backup_plan"):
                    # Continuous auto-backup from Android -> Project folder on PC & Google Drive
                    if not isinstance(data, dict):
                        self._send_json(400, {"ok": False, "error": "invalid_plan"})
                        return
                    res_save = svc.store.save_drawing(data)
                    self._send_json(200, {"ok": True, "saved": res_save.get("saved", {})})

                elif self.path.startswith("/api/projects/sync"):
                    if not isinstance(data, dict):
                        self._send_json(400, {"ok": False, "error": "invalid_sync_payload"})
                        return
                    merged = svc.store.sync_merge(data)
                    svc._set_log(f"Đồng bộ PC ↔ Android OK ({len(merged.get('projects', []))} dự án · {len(merged.get('drawings', []))} bản vẽ)")
                    self._send_json(200, merged)

                elif self.path.startswith("/api/projects/create"):
                    res = svc.store.create_project(str(data.get("name") or ""))
                    if res.get("ok"):
                        svc._set_log(f"Tạo dự án mới: {res['project']['name']}")
                    self._send_json(200, res)

                elif self.path.startswith("/api/projects/select"):
                    res = svc.store.select_project(str(data.get("id") or ""))
                    if res.get("ok"):
                        svc.active_pc_drawing_id = ""
                        svc._set_log(f"Chuyển dự án đang làm việc: {res['project']['name']}")
                    self._send_json(200, res)

                elif self.path.startswith("/api/projects/update"):
                    res = svc.store.update_project(
                        str(data.get("id") or ""),
                        name=data.get("name"),
                        locked=data.get("locked") if "locked" in data else None,
                    )
                    self._send_json(200, res)

                elif self.path.startswith("/api/projects/delete"):
                    res = svc.store.delete_project(str(data.get("id") or ""))
                    if res.get("ok"):
                        svc._set_log("Đã xóa dự án")
                    self._send_json(200, res)

                elif self.path.startswith("/api/projects/backup_pc"):
                    dname = str(data.get("name") or svc.cfg.get("active_pc_drawing_name") or "BanVe_SketchUp").strip()
                    pid = str(data.get("projectId") or svc.store.active_project_id)
                    if data.get("newSession"):
                        svc.active_pc_drawing_id = f"pc-{int(time.time())}"
                    with svc.lock:
                        svc.cfg["active_pc_drawing_name"] = dname
                        save_config(svc.cfg)
                        hist_copy = list(svc.history)
                    svc._auto_backup_pc_session(hist_copy, explicit_name=dname, project_id=pid)
                    skp_targets = svc.store.get_skp_backup_targets(pid, dname)
                    svc._set_log(f"Sao lưu '{dname}' vào dự án '{skp_targets['projectName']}'")
                    self._send_json(200, {"ok": True, "targets": skp_targets, "drawingId": svc.active_pc_drawing_id})

                elif self.path.startswith("/api/drawings/update"):
                    res = svc.store.update_drawing(
                        str(data.get("id") or ""),
                        name=data.get("name"),
                        locked=data.get("locked") if "locked" in data else None,
                        project_id=data.get("projectId"),
                    )
                    self._send_json(200, res)

                elif self.path.startswith("/api/drawings/delete"):
                    res = svc.store.delete_drawing(str(data.get("id") or ""))
                    self._send_json(200, res)

                elif self.path.startswith("/api/drawings/open"):
                    did = str(data.get("id") or "")
                    mode = str(data.get("mode") or "3d").lower()
                    d = svc.store.get_drawing(did)
                    if not d:
                        self._send_json(404, {"ok": False, "error": "Không tìm thấy bản vẽ"})
                        return
                    plan_copy = dict(d)
                    plan_copy["exportMode"] = mode
                    with svc.lock:
                        svc.plan_seq += 1
                        svc.latest_plan = plan_copy
                        pseq = svc.plan_seq
                    self._send_json(200, {"ok": True, "plan_seq": pseq, "name": d.get("name", "")})

                elif self.path.startswith("/api/command"):
                    cmd = str(data.get("cmd", "")).lower()
                    if cmd in ("measure", "single_measure"):
                        with svc.lock:
                            svc.live_mm = None
                        svc.ble.trigger_single_measure()
                    elif cmd == "continuous_start":
                        with svc.lock:
                            svc.live_mm = None
                        svc.ble.start_continuous()
                    elif cmd == "continuous_stop":
                        with svc.lock:
                            svc.live_mm = None
                        svc.ble.stop_continuous()
                    elif cmd == "take_live":
                        if svc.ble.measure_mode != "continuous":
                            self._send_json(200, {"ok": False, "cmd": cmd, "error": "continuous_not_active"})
                            return
                        with svc.lock:
                            mm_val = svc.live_mm
                            lbl = svc.current_label
                        if mm_val is not None and mm_val > 0:
                            svc.record_measurement(mm_val, lbl, "Lấy số đo (Live)", allow_auto_type=True)
                            self._send_json(200, {"ok": True, "cmd": cmd, "mm": mm_val})
                            return
                        else:
                            self._send_json(200, {"ok": False, "cmd": cmd, "error": "no_live_mm"})
                            return
                    elif cmd == "laser_toggle":
                        if svc.ble.measure_mode == "continuous" or svc._laser_is_on():
                            with svc.lock:
                                svc.live_mm = None
                            svc.ble.stop_continuous()
                        else:
                            svc.ble.send_laser_on()
                    elif cmd == "laser_on":
                        svc.ble.send_laser_on()
                    elif cmd == "laser_off":
                        with svc.lock:
                            svc.live_mm = None
                        svc.ble.send_laser_off()
                    elif cmd == "state":
                        svc.ble.send_state()
                    elif cmd == "reconnect":
                        mac = str(data.get("mac") or svc.cfg.get("last_mac") or "").strip()
                        if mac:
                            with svc.lock:
                                svc.cfg["last_mac"] = mac.upper()
                                save_config(svc.cfg)
                            svc.ble.connect(mac)
                    elif cmd == "disconnect":
                        svc.ble.disconnect()
                    elif cmd == "scan":
                        svc.start_scan()
                    elif cmd == "clear":
                        with svc.lock:
                            svc.history.clear()
                            svc.seq = 0
                            svc.pending_rect_mm = None
                    elif cmd == "shutdown":
                        self._send_json(200, {"ok": True})
                        threading.Thread(target=svc.shutdown, daemon=True).start()
                        return
                    self._send_json(200, {"ok": True, "cmd": cmd})

                elif self.path.startswith("/api/shortcuts/state"):
                    if "paused" in data:
                        svc.hotkeys.set_paused(bool(data["paused"]))
                    if "enabled" in data:
                        with svc.lock:
                            svc.cfg["shortcuts_enabled"] = bool(data["enabled"])
                            save_config(svc.cfg)
                        svc.hotkeys.set_enabled(bool(data["enabled"]))
                    self._send_json(200, {"ok": True, "paused": svc.hotkeys.paused, "enabled": svc.hotkeys.enabled})

                elif self.path.startswith("/api/focus_sketchup"):
                    ok = focus_sketchup_window(svc.parent_pid)
                    self._send_json(200, {"ok": ok})

                elif self.path.startswith("/api/config"):
                    with svc.lock:
                        for k in ("auto_type", "sketchup_only", "unit", "include_suffix", "decimal_comma", "press_enter", "mode", "offset_mm", "last_mac", "github_repo", "voice_vi", "voice_style", "voice_unit", "invert_basis", "shortcuts_enabled", "auto_backup_project", "active_pc_drawing_name"):
                            if k in data:
                                svc.cfg[k] = data[k]
                        if "shortcuts" in data and isinstance(data["shortcuts"], dict):
                            merged = dict(DEFAULT_SHORTCUTS)
                            for sk, sv in data["shortcuts"].items():
                                merged[str(sk)] = str(sv or "").strip()
                            svc.cfg["shortcuts"] = merged
                            svc.hotkeys.set_shortcuts(merged)
                        if "shortcuts_enabled" in data:
                            svc.hotkeys.set_enabled(bool(data["shortcuts_enabled"]))
                        if "label" in data:
                            svc.current_label = str(data["label"])
                        if data.get("mode") != "rect":
                            svc.pending_rect_mm = None
                        save_config(svc.cfg)
                    self._send_json(200, {"ok": True, "config": svc.cfg})

                elif self.path.startswith("/api/update/download"):
                    dl_url = str(data.get("download_url") or "").strip()
                    if not dl_url.startswith("https://"):
                        self._send_json(400, {"ok": False, "error": "invalid_url"})
                        return
                    svc.start_rbz_download(dl_url)
                    self._send_json(200, {"ok": True})

                elif self.path.startswith("/api/type"):
                    mm = data.get("mm")
                    if mm is not None:
                        svc.type_into_sketchup(int(round(float(mm))), force=True)
                    self._send_json(200, {"ok": True})

                else:
                    self._send_json(404, {"ok": False, "error": "not_found"})

        try:
            self.http_server = ThreadingHTTPServer(("0.0.0.0", HTTP_PORT), Handler)
            self.http_server.daemon_threads = True
        except OSError:
            return

        self.ble.start(initial_mac=self.cfg.get("last_mac") or None)
        self.hotkeys.start()
        threading.Thread(target=_prewarm_ngoc_huyen_samples, daemon=True).start()
        threading.Thread(target=self._udp_discovery_loop, daemon=True).start()
        if self.parent_pid > 0:
            threading.Thread(target=self._parent_watchdog_loop, daemon=True).start()

        try:
            self.http_server.serve_forever()
        finally:
            self.shutdown()

    def start_rbz_download(self, dl_url: str):
        with self.lock:
            if self.update_state.get("downloading"):
                return
            self.update_state = {"downloading": True, "percent": 0, "status": "downloading", "path": "", "error": ""}

        def _dl():
            try:
                dst = os.path.join(tempfile.gettempdir(), "SIn_SketchUp_Update.rbz")
                req = urllib.request.Request(dl_url, headers={"User-Agent": f"SIn-Updater/{APP_VERSION}"})
                with urllib.request.urlopen(req, timeout=30) as resp:
                    total = int(resp.headers.get("Content-Length", "0") or "0")
                    done = 0
                    with open(dst, "wb") as f:
                        while True:
                            chunk = resp.read(65536)
                            if not chunk:
                                break
                            f.write(chunk)
                            done += len(chunk)
                            pct = int(done * 100 / total) if total > 0 else 50
                            with self.lock:
                                self.update_state["percent"] = min(99, pct)
                with self.lock:
                    self.update_state = {"downloading": False, "percent": 100, "status": "ready", "path": dst, "error": ""}
                self._set_log(f"Đã tải bản cập nhật RBZ: {dst}")
            except Exception as e:
                with self.lock:
                    self.update_state = {"downloading": False, "percent": 0, "status": "error", "path": "", "error": str(e)}

        threading.Thread(target=_dl, daemon=True).start()

    def _udp_discovery_loop(self):
        try:
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            sock.bind(("0.0.0.0", UDP_DISCOVERY_PORT))
            sock.settimeout(1.0)
            self.udp_sock = sock
            hostname = socket.gethostname()
            while not self.stop_event.is_set():
                try:
                    data, addr = sock.recvfrom(512)
                except socket.timeout:
                    continue
                except Exception:
                    break
                if b"NF274S_DISCOVER" in data or b"SIN_DISCOVER" in data:
                    reply = json.dumps({
                        "app": "SIn",
                        "pc": f"{hostname} (SIn SketchUp)",
                        "ip": get_local_lan_ip(),
                        "port": HTTP_PORT,
                        "gdrive": os.path.isdir(r"H:\My Drive"),
                    }).encode("utf-8")
                    try:
                        sock.sendto(reply, addr)
                    except Exception:
                        pass
        except Exception:
            pass

    def _parent_watchdog_loop(self):
        while not self.stop_event.is_set():
            time.sleep(2.5)
            if not is_pid_alive(self.parent_pid):
                self.shutdown()
                os._exit(0)

    def shutdown(self):
        if self.stop_event.is_set():
            return
        self.stop_event.set()
        try:
            self.hotkeys.stop()
        except Exception:
            pass
        try:
            self.ble.stop()
        except Exception:
            pass
        if self.udp_sock:
            try:
                self.udp_sock.close()
            except Exception:
                pass
        if self.http_server:
            try:
                self.http_server.shutdown()
                self.http_server.server_close()
            except Exception:
                pass


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--parent-pid", type=int, default=0)
    args = parser.parse_args()
    svc = SInSketchUpService(parent_pid=args.parent_pid)
    svc.run()


if __name__ == "__main__":
    main()
