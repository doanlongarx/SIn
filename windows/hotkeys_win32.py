"""
Global Low-Level Keyboard Shortcut Manager (Win32 WH_KEYBOARD_LL) for SIn SketchUp Plugin.
Intercepts configured shortcuts ONLY when SketchUp (or SIn HtmlDialog) is the foreground window,
never intercepts SendInput-injected keystrokes (VCB typing), and never blocks while recording or typing in inputs.
"""
import ctypes
from ctypes import wintypes
import queue
import threading
import time
from typing import Callable, Dict, Optional, Set, Tuple

user32 = ctypes.windll.user32
kernel32 = ctypes.windll.kernel32

WH_KEYBOARD_LL = 13
WM_KEYDOWN = 0x0100
WM_KEYUP = 0x0101
WM_SYSKEYDOWN = 0x0104
WM_SYSKEYUP = 0x0105
WM_QUIT = 0x0012
LLKHF_INJECTED = 0x10

VK_SHIFT = 0x10
VK_CONTROL = 0x11
VK_MENU = 0x12
MODIFIER_VKS = {0x10, 0x11, 0x12, 0xA0, 0xA1, 0xA2, 0xA3, 0xA4, 0xA5, 0x5B, 0x5C}

LRESULT = ctypes.c_ssize_t
WPARAM = ctypes.c_size_t
LPARAM = ctypes.c_ssize_t
HHOOK = ctypes.c_void_p
HMODULE = ctypes.c_void_p
ULONG_PTR = ctypes.c_size_t


class KBDLLHOOKSTRUCT(ctypes.Structure):
    _fields_ = [
        ("vkCode", wintypes.DWORD),
        ("scanCode", wintypes.DWORD),
        ("flags", wintypes.DWORD),
        ("time", wintypes.DWORD),
        ("dwExtraInfo", ULONG_PTR),
    ]


LOWLEVELKEYBOARDPROC = ctypes.CFUNCTYPE(LRESULT, ctypes.c_int, WPARAM, LPARAM)

user32.SetWindowsHookExW.argtypes = (ctypes.c_int, LOWLEVELKEYBOARDPROC, HMODULE, wintypes.DWORD)
user32.SetWindowsHookExW.restype = HHOOK
user32.CallNextHookEx.argtypes = (HHOOK, ctypes.c_int, WPARAM, LPARAM)
user32.CallNextHookEx.restype = LRESULT
user32.UnhookWindowsHookEx.argtypes = (HHOOK,)
user32.UnhookWindowsHookEx.restype = wintypes.BOOL
user32.GetAsyncKeyState.argtypes = (ctypes.c_int,)
user32.GetAsyncKeyState.restype = ctypes.c_short
user32.PostThreadMessageW.argtypes = (wintypes.DWORD, wintypes.UINT, WPARAM, LPARAM)
user32.PostThreadMessageW.restype = wintypes.BOOL
kernel32.GetCurrentThreadId.argtypes = ()
kernel32.GetCurrentThreadId.restype = wintypes.DWORD


DEFAULT_SHORTCUTS: Dict[str, str] = {
    "single_measure": "F2",
    "laser_on": "F3",
    "laser_off": "F4",
    "continuous_toggle": "F5",
    "take_live": "F6",
    "draft_line": "F7",
    "draft_rect": "F8",
    "draft_select": "F9",
    "new_drawing": "Ctrl+Shift+N",
    "axis_+y": "Alt+Up",
    "axis_-y": "Alt+Down",
    "axis_-x": "Alt+Left",
    "axis_+x": "Alt+Right",
    "axis_+z": "Alt+PageUp",
    "axis_-z": "Alt+PageDown",
    "draw_wall": "Alt+W",
    "pushpull": "Alt+P",
    "close_face": "Alt+C",
    "reset_origin": "Alt+O",
    "flip_anchor": "Alt+F",
    "apply_dim": "Alt+M",
    "toggle_voice": "Alt+V",
}


_KEY_NAME_TO_VK: Dict[str, int] = {
    "BACKSPACE": 0x08,
    "TAB": 0x09,
    "ENTER": 0x0D,
    "PAUSE": 0x13,
    "ESC": 0x1B,
    "ESCAPE": 0x1B,
    "SPACE": 0x20,
    "PAGEUP": 0x21,
    "PGUP": 0x21,
    "PAGEDOWN": 0x22,
    "PGDN": 0x22,
    "END": 0x23,
    "HOME": 0x24,
    "LEFT": 0x25,
    "ARROWLEFT": 0x25,
    "UP": 0x26,
    "ARROWUP": 0x26,
    "RIGHT": 0x27,
    "ARROWRIGHT": 0x27,
    "DOWN": 0x28,
    "ARROWDOWN": 0x28,
    "INSERT": 0x2D,
    "INS": 0x2D,
    "DELETE": 0x2E,
    "DEL": 0x2E,
    "NUMPAD0": 0x60,
    "NUMPAD1": 0x61,
    "NUMPAD2": 0x62,
    "NUMPAD3": 0x63,
    "NUMPAD4": 0x64,
    "NUMPAD5": 0x65,
    "NUMPAD6": 0x66,
    "NUMPAD7": 0x67,
    "NUMPAD8": 0x68,
    "NUMPAD9": 0x69,
    "NUMPADMULTIPLY": 0x6A,
    "NUMPADADD": 0x6B,
    "NUMPADSUBTRACT": 0x6D,
    "NUMPADDECIMAL": 0x6E,
    "NUMPADDIVIDE": 0x6F,
    "F1": 0x70,
    "F2": 0x71,
    "F3": 0x72,
    "F4": 0x73,
    "F5": 0x74,
    "F6": 0x75,
    "F7": 0x76,
    "F8": 0x77,
    "F9": 0x78,
    "F10": 0x79,
    "F11": 0x7A,
    "F12": 0x7B,
    "SEMICOLON": 0xBA,
    ";": 0xBA,
    "EQUAL": 0xBB,
    "=": 0xBB,
    "COMMA": 0xBC,
    ",": 0xBC,
    "MINUS": 0xBD,
    "-": 0xBD,
    "PERIOD": 0xBE,
    ".": 0xBE,
    "SLASH": 0xBF,
    "/": 0xBF,
    "BACKQUOTE": 0xC0,
    "`": 0xC0,
    "BRACKETLEFT": 0xDB,
    "[": 0xDB,
    "BACKSLASH": 0xDC,
    "\\": 0xDC,
    "BRACKETRIGHT": 0xDD,
    "]": 0xDD,
    "QUOTE": 0xDE,
    "'": 0xDE,
}

for _c in range(ord("A"), ord("Z") + 1):
    _KEY_NAME_TO_VK[chr(_c)] = _c
for _d in range(ord("0"), ord("9") + 1):
    _KEY_NAME_TO_VK[chr(_d)] = _d


def parse_combo(combo: str) -> Optional[Tuple[int, bool, bool, bool]]:
    """Parses strings like 'Ctrl+Shift+N', 'Alt+Up', 'F2' into (vk, ctrl, alt, shift)."""
    if not combo or not isinstance(combo, str):
        return None
    parts = [p.strip() for p in combo.split("+") if p.strip()]
    if not parts:
        return None
    ctrl = False
    alt = False
    shift = False
    key_part = None
    for p in parts:
        up = p.upper()
        if up in ("CTRL", "CONTROL"):
            ctrl = True
        elif up in ("ALT", "OPTION"):
            alt = True
        elif up == "SHIFT":
            shift = True
        else:
            key_part = up
    if not key_part:
        return None
    vk = _KEY_NAME_TO_VK.get(key_part)
    if vk is None:
        return None
    return (vk, ctrl, alt, shift)


class GlobalHotkeyManager:
    """Runs a dedicated WH_KEYBOARD_LL pump thread and dispatches SketchUp-scoped shortcut events."""

    def __init__(
        self,
        is_target_focused_fn: Callable[[], bool],
        on_hotkey: Callable[[str, str, str], None],
    ):
        self._is_target_focused_fn = is_target_focused_fn
        self._on_hotkey = on_hotkey

        self.enabled = True
        self.paused = False  # True while recording a shortcut or focused in a text input
        self._target_focused_cache = False
        self._lookup: Dict[Tuple[int, bool, bool, bool], Tuple[str, str]] = {}
        self._pressed_vks: Dict[int, Tuple[str, str]] = {}
        self._lock = threading.Lock()

        self._stop_event = threading.Event()
        self._dispatch_q: "queue.SimpleQueue[Tuple[str, str, str]]" = queue.SimpleQueue()
        self._hook_thread: Optional[threading.Thread] = None
        self._hook_tid: int = 0
        self._hook_id: Optional[HHOOK] = None
        self._hook_cb: Optional[LOWLEVELKEYBOARDPROC] = None

    def set_shortcuts(self, mapping: Dict[str, str]):
        table: Dict[Tuple[int, bool, bool, bool], Tuple[str, str]] = {}
        for action_id, combo in (mapping or {}).items():
            parsed = parse_combo(str(combo or ""))
            if parsed is not None:
                table[parsed] = (str(action_id), str(combo).strip())
        with self._lock:
            self._lookup = table
            self._pressed_vks.clear()

    def set_enabled(self, enabled: bool):
        self.enabled = bool(enabled)

    def set_paused(self, paused: bool):
        self.paused = bool(paused)
        if paused:
            with self._lock:
                self._pressed_vks.clear()

    def start(self):
        if self._hook_thread and self._hook_thread.is_alive():
            return
        self._stop_event.clear()
        threading.Thread(target=self._focus_watcher_loop, daemon=True).start()
        threading.Thread(target=self._dispatch_loop, daemon=True).start()
        self._hook_thread = threading.Thread(target=self._hook_pump_loop, daemon=True)
        self._hook_thread.start()

    def stop(self):
        self._stop_event.set()
        if self._hook_tid:
            try:
                user32.PostThreadMessageW(self._hook_tid, WM_QUIT, 0, 0)
            except Exception:
                pass
        try:
            self._dispatch_q.put(("__STOP__", "", ""))
        except Exception:
            pass

    def _focus_watcher_loop(self):
        while not self._stop_event.is_set():
            try:
                self._target_focused_cache = bool(self._is_target_focused_fn())
            except Exception:
                self._target_focused_cache = False
            time.sleep(0.10)

    def _dispatch_loop(self):
        while not self._stop_event.is_set():
            try:
                action_id, combo, phase = self._dispatch_q.get(timeout=0.5)
            except queue.Empty:
                continue
            if action_id == "__STOP__":
                break
            try:
                self._on_hotkey(action_id, combo, phase)
            except Exception:
                pass

    def _hook_pump_loop(self):
        self._hook_tid = int(kernel32.GetCurrentThreadId())

        def _proc(nCode: int, wParam: int, lParam: int) -> int:
            if nCode >= 0 and lParam:
                try:
                    kb = ctypes.cast(lParam, ctypes.POINTER(KBDLLHOOKSTRUCT)).contents
                    # Never touch SendInput-synthesized keys (VCB auto-typing)
                    if (kb.flags & LLKHF_INJECTED) != 0:
                        return user32.CallNextHookEx(self._hook_id, nCode, wParam, lParam)

                    vk = int(kb.vkCode)
                    is_down = wParam in (WM_KEYDOWN, WM_SYSKEYDOWN)
                    is_up = wParam in (WM_KEYUP, WM_SYSKEYUP)

                    if is_up:
                        info = self._pressed_vks.pop(vk, None)
                        if info is not None:
                            self._dispatch_q.put((info[0], info[1], "up"))
                        return user32.CallNextHookEx(self._hook_id, nCode, wParam, lParam)

                    if is_down and vk not in MODIFIER_VKS:
                        if self.enabled and not self.paused and self._target_focused_cache:
                            ctrl = (user32.GetAsyncKeyState(VK_CONTROL) & 0x8000) != 0
                            alt = (user32.GetAsyncKeyState(VK_MENU) & 0x8000) != 0
                            shift = (user32.GetAsyncKeyState(VK_SHIFT) & 0x8000) != 0
                            match = self._lookup.get((vk, ctrl, alt, shift))
                            if match is not None:
                                if vk not in self._pressed_vks:
                                    self._pressed_vks[vk] = match
                                    self._dispatch_q.put((match[0], match[1], "down"))
                                # Swallow matched shortcut so SketchUp does not beep/conflict
                                return 1
                except Exception:
                    pass
            return user32.CallNextHookEx(self._hook_id, nCode, wParam, lParam)

        self._hook_cb = LOWLEVELKEYBOARDPROC(_proc)
        self._hook_id = user32.SetWindowsHookExW(WH_KEYBOARD_LL, self._hook_cb, None, 0)
        if not self._hook_id:
            return
        try:
            msg = wintypes.MSG()
            while not self._stop_event.is_set():
                ret = user32.GetMessageW(ctypes.byref(msg), None, 0, 0)
                if ret <= 0:
                    break
                user32.TranslateMessage(ctypes.byref(msg))
                user32.DispatchMessageW(ctypes.byref(msg))
        finally:
            if self._hook_id:
                try:
                    user32.UnhookWindowsHookEx(self._hook_id)
                except Exception:
                    pass
                self._hook_id = None
