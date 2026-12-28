"""
Win32 Keyboard Injection & Foreground Window Inspector for SketchUp / CAD / Excel.
Uses SendInput with KEYEVENTF_UNICODE so Vietnamese IME (UniKey / EVKey) NEVER garbles numbers!
"""
import ctypes
from ctypes import wintypes
import os
import time
from typing import Tuple

user32 = ctypes.windll.user32
kernel32 = ctypes.windll.kernel32

INPUT_KEYBOARD = 1
KEYEVENTF_KEYUP = 0x0002
KEYEVENTF_UNICODE = 0x0004
VK_RETURN = 0x0D
PROCESS_QUERY_LIMITED_INFORMATION = 0x1000

ULONG_PTR = ctypes.c_uint64 if ctypes.sizeof(ctypes.c_void_p) == 8 else ctypes.c_uint32


class KEYBDINPUT(ctypes.Structure):
    _fields_ = [
        ("wVk", wintypes.WORD),
        ("wScan", wintypes.WORD),
        ("dwFlags", wintypes.DWORD),
        ("time", wintypes.DWORD),
        ("dwExtraInfo", ULONG_PTR),
    ]


class MOUSEINPUT(ctypes.Structure):
    _fields_ = [
        ("dx", wintypes.LONG),
        ("dy", wintypes.LONG),
        ("mouseData", wintypes.DWORD),
        ("dwFlags", wintypes.DWORD),
        ("time", wintypes.DWORD),
        ("dwExtraInfo", ULONG_PTR),
    ]


class HARDWAREINPUT(ctypes.Structure):
    _fields_ = [
        ("uMsg", wintypes.DWORD),
        ("wParamL", wintypes.WORD),
        ("wParamH", wintypes.WORD),
    ]


class _INPUT_UNION(ctypes.Union):
    _fields_ = [("ki", KEYBDINPUT), ("mi", MOUSEINPUT), ("hi", HARDWAREINPUT)]


class INPUT(ctypes.Structure):
    _fields_ = [("type", wintypes.DWORD), ("union", _INPUT_UNION)]


def get_foreground_process_info() -> Tuple[str, str]:
    """Returns (exe_name_lower, window_title) of the currently focused Windows window."""
    try:
        hwnd = user32.GetForegroundWindow()
        if not hwnd:
            return "", ""
        length = user32.GetWindowTextLengthW(hwnd)
        title_buf = ctypes.create_unicode_buffer(length + 1)
        user32.GetWindowTextW(hwnd, title_buf, length + 1)
        title = title_buf.value

        pid = wintypes.DWORD()
        user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
        exe_name = ""
        hproc = kernel32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, pid.value)
        if hproc:
            try:
                buf = ctypes.create_unicode_buffer(512)
                size = wintypes.DWORD(512)
                if kernel32.QueryFullProcessImageNameW(hproc, 0, buf, ctypes.byref(size)):
                    exe_name = os.path.basename(buf.value).lower()
            finally:
                kernel32.CloseHandle(hproc)
        return exe_name, title
    except Exception:
        return "", ""


def is_sketchup_focused() -> bool:
    exe, title = get_foreground_process_info()
    tl = title.lower()
    return "sketchup" in exe or "sketchup" in tl or tl.startswith("sin.")


def is_sketchup_running() -> bool:
    """Quick check if any SketchUp top-level window exists."""
    found = [False]

    @ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM)
    def enum_cb(hwnd, lparam):
        if user32.IsWindowVisible(hwnd):
            n = user32.GetWindowTextLengthW(hwnd)
            if n > 0:
                buf = ctypes.create_unicode_buffer(n + 1)
                user32.GetWindowTextW(hwnd, buf, n + 1)
                if "sketchup" in buf.value.lower():
                    found[0] = True
                    return False
        return True

    try:
        user32.EnumWindows(enum_cb, 0)
    except Exception:
        pass
    return found[0]


def focus_sketchup_window(parent_pid: int = 0) -> bool:
    """Reliably brings the main SketchUp 3D viewport window (not SIn HtmlDialog) to foreground."""
    GW_OWNER = 4
    target = [0]

    @ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM)
    def enum_cb(hwnd, lparam):
        if not user32.IsWindowVisible(hwnd):
            return True
        if user32.GetWindow(hwnd, GW_OWNER):
            return True
        n = user32.GetWindowTextLengthW(hwnd)
        if n <= 0:
            return True
        buf = ctypes.create_unicode_buffer(n + 1)
        user32.GetWindowTextW(hwnd, buf, n + 1)
        tl = buf.value.lower()
        if tl.startswith("sin."):
            return True
        if parent_pid > 0:
            pid = wintypes.DWORD()
            user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
            if pid.value == parent_pid:
                target[0] = hwnd
                return False
        if "sketchup" in tl:
            target[0] = hwnd
            return False
        return True

    try:
        user32.EnumWindows(enum_cb, 0)
        hwnd = target[0]
        if not hwnd:
            return False
        fg = user32.GetForegroundWindow()
        if fg == hwnd:
            return True
        cur_tid = kernel32.GetCurrentThreadId()
        fg_tid = user32.GetWindowThreadProcessId(fg, None) if fg else 0
        tgt_tid = user32.GetWindowThreadProcessId(hwnd, None)
        attached_fg = False
        attached_tgt = False
        if fg_tid and fg_tid != cur_tid:
            attached_fg = bool(user32.AttachThreadInput(cur_tid, fg_tid, True))
        if tgt_tid and tgt_tid != cur_tid and tgt_tid != fg_tid:
            attached_tgt = bool(user32.AttachThreadInput(cur_tid, tgt_tid, True))
        try:
            user32.BringWindowToTop(hwnd)
            user32.SetForegroundWindow(hwnd)
            user32.SetFocus(hwnd)
        finally:
            if attached_tgt:
                user32.AttachThreadInput(cur_tid, tgt_tid, False)
            if attached_fg:
                user32.AttachThreadInput(cur_tid, fg_tid, False)
        return True
    except Exception:
        return False


def send_unicode_string(text: str, press_enter: bool = True, char_delay: float = 0.006):
    """Types exact ASCII/Unicode text via SendInput (immune to UniKey/EVKey IME)."""
    for ch in text:
        code = ord(ch)
        inp_down = INPUT(
            type=INPUT_KEYBOARD,
            union=_INPUT_UNION(ki=KEYBDINPUT(wVk=0, wScan=code, dwFlags=KEYEVENTF_UNICODE, time=0, dwExtraInfo=0)),
        )
        inp_up = INPUT(
            type=INPUT_KEYBOARD,
            union=_INPUT_UNION(
                ki=KEYBDINPUT(wVk=0, wScan=code, dwFlags=KEYEVENTF_UNICODE | KEYEVENTF_KEYUP, time=0, dwExtraInfo=0)
            ),
        )
        arr = (INPUT * 2)(inp_down, inp_up)
        user32.SendInput(2, arr, ctypes.sizeof(INPUT))
        if char_delay > 0:
            time.sleep(char_delay)

    if press_enter:
        time.sleep(0.015)
        inp_down = INPUT(
            type=INPUT_KEYBOARD,
            union=_INPUT_UNION(ki=KEYBDINPUT(wVk=VK_RETURN, wScan=0, dwFlags=0, time=0, dwExtraInfo=0)),
        )
        inp_up = INPUT(
            type=INPUT_KEYBOARD,
            union=_INPUT_UNION(ki=KEYBDINPUT(wVk=VK_RETURN, wScan=0, dwFlags=KEYEVENTF_KEYUP, time=0, dwExtraInfo=0)),
        )
        arr = (INPUT * 2)(inp_down, inp_up)
        user32.SendInput(2, arr, ctypes.sizeof(INPUT))


def format_dimension(
    mm: int,
    unit: str = "mm",
    include_suffix: bool = False,
    decimal_comma: bool = False,
    offset_mm: int = 0,
) -> str:
    adj_mm = max(0, mm + offset_mm)
    if unit == "mm":
        val_str = str(int(round(adj_mm)))
        suffix = "mm"
    elif unit == "cm":
        val_str = f"{adj_mm / 10.0:.1f}".rstrip("0").rstrip(".")
        suffix = "cm"
    else:  # meters
        val_str = f"{adj_mm / 1000.0:.3f}"
        suffix = "m"

    if decimal_comma:
        val_str = val_str.replace(".", ",")
    return f"{val_str}{suffix}" if include_suffix else val_str
