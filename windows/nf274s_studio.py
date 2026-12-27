"""
NF-274S Laser Studio — Windows Desktop App & SketchUp Bridge
- Direct Bluetooth LE connection to NOYAFA NF-274S (NF27-*)
- Auto-types live measurements directly into SketchUp VCB (or AutoCAD / Excel)
- Local HTTP/UDP Bridge for Android companion app & SketchUp 2025 Ruby Plugin
- Compact Always-on-Top HUD mode for drawing in SketchUp
"""
import csv
import datetime
import json
import os
import shutil
import socket
import sys
import threading
import time
import tkinter as tk
from tkinter import filedialog, messagebox, ttk
from typing import Any, Dict, List, Optional

from ble_nf274s import NF274SBleManager
from lan_bridge import HTTP_PORT, LanBridgeServer, get_local_lan_ip
from sketchup_injector import (
    focus_sketchup_window,
    format_dimension,
    get_foreground_process_info,
    is_sketchup_focused,
    is_sketchup_running,
    send_unicode_string,
)

APP_NAME = "NF-274S Laser Studio"
APP_VERSION = "1.0.0"

CONFIG_DIR = os.path.join(os.environ.get("APPDATA", os.path.expanduser("~")), "NF274sLaserStudio")
CONFIG_PATH = os.path.join(CONFIG_DIR, "config.json")

# Colors (Modern Dark Slate)
BG_MAIN = "#0F172A"
BG_CARD = "#1E293B"
BG_CARD_ALT = "#162032"
BG_INPUT = "#0B1220"
BORDER = "#334155"
TEXT_MAIN = "#F8FAFC"
TEXT_SUB = "#94A3B8"
ACCENT = "#38BDF8"
GREEN = "#22C55E"
AMBER = "#F59E0B"
RED = "#EF4444"
PURPLE = "#A855F7"


def resource_base_dir() -> str:
    if getattr(sys, "frozen", False) and hasattr(sys, "_MEIPASS"):
        return sys._MEIPASS
    return os.path.dirname(os.path.abspath(__file__))


def load_config() -> Dict[str, Any]:
    defaults = {
        "last_mac": "76:C1:31:50:24:B8",
        "auto_type": True,
        "sketchup_only": True,
        "unit": "mm",
        "include_suffix": False,
        "decimal_comma": False,
        "press_enter": True,
        "mode": "single",  # single | rect
        "offset_mm": 0,
        "always_on_top": False,
    }
    try:
        if os.path.exists(CONFIG_PATH):
            with open(CONFIG_PATH, "r", encoding="utf-8") as f:
                data = json.load(f)
                defaults.update(data)
    except Exception:
        pass
    return defaults


def save_config(cfg: Dict[str, Any]):
    try:
        os.makedirs(CONFIG_DIR, exist_ok=True)
        with open(CONFIG_PATH, "w", encoding="utf-8") as f:
            json.dump(cfg, f, indent=2, ensure_ascii=False)
    except Exception:
        pass


def install_sketchup_plugin_files() -> List[str]:
    """Copies nf274s_laser_bridge.rb + folder to all detected SketchUp Plugins dirs."""
    src_candidates = [
        os.path.join(resource_base_dir(), "sketchup-plugin"),
        os.path.abspath(os.path.join(resource_base_dir(), "..", "sketchup-plugin")),
    ]
    src_dir = next((p for p in src_candidates if os.path.isdir(p)), None)
    if not src_dir:
        return []

    appdata = os.environ.get("APPDATA", "")
    su_root = os.path.join(appdata, "SketchUp")
    installed = []
    if os.path.isdir(su_root):
        for entry in os.listdir(su_root):
            plugins_dir = os.path.join(su_root, entry, "SketchUp", "Plugins")
            if os.path.isdir(plugins_dir):
                rb_src = os.path.join(src_dir, "nf274s_laser_bridge.rb")
                folder_src = os.path.join(src_dir, "nf274s_laser_bridge")
                if os.path.isfile(rb_src):
                    shutil.copy2(rb_src, os.path.join(plugins_dir, "nf274s_laser_bridge.rb"))
                if os.path.isdir(folder_src):
                    dst_folder = os.path.join(plugins_dir, "nf274s_laser_bridge")
                    if os.path.exists(dst_folder):
                        shutil.rmtree(dst_folder)
                    shutil.copytree(folder_src, dst_folder)
                installed.append(plugins_dir)
    return installed


class NF274SStudioApp:
    def __init__(self, root: tk.Tk):
        self.root = root
        self.root.title(f"{APP_NAME} v{APP_VERSION}")
        self.root.configure(bg=BG_MAIN)
        self.root.geometry("820x690")
        self.root.minsize(720, 600)

        self.cfg = load_config()
        self.history: List[Dict[str, Any]] = []
        self.seq = 0
        self.last_mm: Optional[int] = None
        self.pending_rect_mm: Optional[int] = None
        self.hud_mode = False
        self.saved_geometry = "820x690"

        # Tkinter vars
        self.var_auto_type = tk.BooleanVar(value=self.cfg["auto_type"])
        self.var_su_only = tk.BooleanVar(value=self.cfg["sketchup_only"])
        self.var_unit = tk.StringVar(value=self.cfg["unit"])
        self.var_suffix = tk.BooleanVar(value=self.cfg["include_suffix"])
        self.var_comma = tk.BooleanVar(value=self.cfg["decimal_comma"])
        self.var_enter = tk.BooleanVar(value=self.cfg["press_enter"])
        self.var_mode = tk.StringVar(value=self.cfg["mode"])
        self.var_offset = tk.StringVar(value=str(self.cfg["offset_mm"]))
        self.var_topmost = tk.BooleanVar(value=self.cfg["always_on_top"])
        self.var_label = tk.StringVar(value="")
        self.var_mac = tk.StringVar(value=self.cfg["last_mac"])

        self._apply_styles()
        self._build_ui()
        self._build_hud_frame()

        self.root.attributes("-topmost", self.var_topmost.get())

        # Start BLE manager
        self.ble = NF274SBleManager(
            on_distance=self._on_ble_distance,
            on_status=self._on_ble_status,
            on_log=self._on_ble_log,
        )
        self.ble.start(initial_mac=self.cfg["last_mac"] or None)

        # Start HTTP + UDP LAN Bridge (for Android & SketchUp Ruby Plugin)
        self.bridge = LanBridgeServer(
            on_remote_measure=self._on_remote_measure,
            on_remote_command=self._on_remote_command,
            get_state_snapshot=self._get_state_snapshot,
        )
        try:
            self.bridge.start()
            self._append_log(f"LAN & SketchUp Bridge sẵn sàng tại http://{get_local_lan_ip()}:{HTTP_PORT}")
        except Exception as e:
            self._append_log(f"Cảnh báo cổng {HTTP_PORT}: {e}")

        # Periodic UI status refresh (SketchUp focus indicator)
        self._poll_ui()
        self.root.protocol("WM_DELETE_WINDOW", self._on_close)

    def _apply_styles(self):
        style = ttk.Style()
        try:
            style.theme_use("clam")
        except Exception:
            pass
        style.configure(
            "Treeview",
            background=BG_INPUT,
            foreground=TEXT_MAIN,
            fieldbackground=BG_INPUT,
            rowheight=26,
            borderwidth=0,
            font=("Segoe UI", 10),
        )
        style.configure(
            "Treeview.Heading",
            background=BG_CARD,
            foreground=TEXT_SUB,
            relief="flat",
            font=("Segoe UI", 9, "bold"),
        )
        style.map("Treeview", background=[("selected", "#1D4ED8")], foreground=[("selected", "#FFFFFF")])

    def _btn(self, parent, text, cmd, bg=BG_CARD, fg=TEXT_MAIN, font=("Segoe UI", 9, "bold"), padx=12, pady=6):
        return tk.Button(
            parent,
            text=text,
            command=cmd,
            bg=bg,
            fg=fg,
            activebackground=bg,
            activeforeground=fg,
            relief="flat",
            bd=0,
            cursor="hand2",
            font=font,
            padx=padx,
            pady=pady,
        )

    def _build_ui(self):
        self.main_frame = tk.Frame(self.root, bg=BG_MAIN)
        self.main_frame.pack(fill="both", expand=True, padx=14, pady=12)

        # === TOP HEADER BAR ===
        top = tk.Frame(self.main_frame, bg=BG_MAIN)
        top.pack(fill="x", pady=(0, 10))

        left_hdr = tk.Frame(top, bg=BG_MAIN)
        left_hdr.pack(side="left")
        tk.Label(
            left_hdr,
            text="NF-274S LASER STUDIO",
            bg=BG_MAIN,
            fg=TEXT_MAIN,
            font=("Segoe UI", 14, "bold"),
        ).pack(anchor="w")
        self.lbl_lan = tk.Label(
            left_hdr,
            text=f"Wi-Fi Bridge: {get_local_lan_ip()}:{HTTP_PORT}  •  Sẵn sàng nhận từ Android & SketchUp 2025",
            bg=BG_MAIN,
            fg=TEXT_SUB,
            font=("Segoe UI", 9),
        )
        self.lbl_lan.pack(anchor="w")

        right_hdr = tk.Frame(top, bg=BG_MAIN)
        right_hdr.pack(side="right")
        self._btn(right_hdr, "📌 Ghim nhỏ gọn (HUD)", self.toggle_hud_mode, bg="#1E3A5F", fg=ACCENT).pack(
            side="right", padx=(6, 0)
        )
        self.chk_top = tk.Checkbutton(
            right_hdr,
            text="Luôn nổi",
            variable=self.var_topmost,
            command=self._save_and_apply_opts,
            bg=BG_MAIN,
            fg=TEXT_SUB,
            selectcolor=BG_CARD,
            activebackground=BG_MAIN,
            activeforeground=TEXT_MAIN,
            font=("Segoe UI", 9),
        )
        self.chk_top.pack(side="right", padx=6)

        # === STATUS PILLS BAR ===
        status_bar = tk.Frame(self.main_frame, bg=BG_CARD, highlightbackground=BORDER, highlightthickness=1)
        status_bar.pack(fill="x", pady=(0, 10))
        sb_in = tk.Frame(status_bar, bg=BG_CARD)
        sb_in.pack(fill="x", padx=12, pady=8)

        self.lbl_ble_pill = tk.Label(
            sb_in, text="● BLE: Đang tìm NF-274S...", bg=BG_CARD, fg=AMBER, font=("Segoe UI", 9, "bold")
        )
        self.lbl_ble_pill.pack(side="left")

        self.lbl_su_pill = tk.Label(
            sb_in, text="● SketchUp: Đang kiểm tra...", bg=BG_CARD, fg=TEXT_SUB, font=("Segoe UI", 9, "bold")
        )
        self.lbl_su_pill.pack(side="left", padx=(18, 0))

        self._btn(sb_in, "🔍 Quét thước", self._open_scan_dialog, bg="#334155", padx=10, pady=4).pack(
            side="right", padx=(6, 0)
        )
        self._btn(sb_in, "🔄 Kết nối lại", self._reconnect_ble, bg="#334155", padx=10, pady=4).pack(side="right")

        # === MIDDLE ROW: LIVE READOUT + SKETCHUP CONTROLS ===
        mid = tk.Frame(self.main_frame, bg=BG_MAIN)
        mid.pack(fill="x", pady=(0, 10))

        # Left card: Live measurement & controls
        card_read = tk.Frame(mid, bg=BG_CARD, highlightbackground=BORDER, highlightthickness=1)
        card_read.pack(side="left", fill="both", expand=True, padx=(0, 8))
        cr = tk.Frame(card_read, bg=BG_CARD)
        cr.pack(fill="both", expand=True, padx=14, pady=12)

        tk.Label(cr, text="SỐ ĐO HIỆN TẠI", bg=BG_CARD, fg=TEXT_SUB, font=("Segoe UI", 8, "bold")).pack(anchor="w")
        self.lbl_big_val = tk.Label(
            cr, text="--- mm", bg=BG_CARD, fg=ACCENT, font=("Consolas", 34, "bold")
        )
        self.lbl_big_val.pack(anchor="w", pady=(2, 0))
        self.lbl_sub_val = tk.Label(
            cr, text="0.000 m  |  0.0 cm  •  Chờ bấm đo trên thước hoặc app", bg=BG_CARD, fg=TEXT_SUB, font=("Segoe UI", 10)
        )
        self.lbl_sub_val.pack(anchor="w", pady=(0, 10))

        # Label input for next measurement
        lbl_row = tk.Frame(cr, bg=BG_CARD)
        lbl_row.pack(fill="x", pady=(0, 10))
        tk.Label(lbl_row, text="Ghi chú lần đo:", bg=BG_CARD, fg=TEXT_SUB, font=("Segoe UI", 9)).pack(side="left")
        tk.Entry(
            lbl_row,
            textvariable=self.var_label,
            bg=BG_INPUT,
            fg=TEXT_MAIN,
            insertbackground=TEXT_MAIN,
            relief="flat",
            font=("Segoe UI", 10),
        ).pack(side="left", fill="x", expand=True, padx=(8, 0), ipady=4)

        btn_row = tk.Frame(cr, bg=BG_CARD)
        btn_row.pack(fill="x")
        self._btn(btn_row, "⚡ ĐO NGAY", self._cmd_measure, bg="#0284C7", fg="#FFFFFF", font=("Segoe UI", 10, "bold"), padx=14, pady=8).pack(
            side="left", padx=(0, 6)
        )
        self._btn(btn_row, "🔴 Bật Laser", self.ble_laser_on, bg="#991B1B", fg="#FFFFFF", pady=8).pack(
            side="left", padx=(0, 6)
        )
        self._btn(btn_row, "⚫ Tắt Laser", self.ble_laser_off, bg="#334155", fg=TEXT_MAIN, pady=8).pack(
            side="left", padx=(0, 6)
        )
        self._btn(btn_row, "📋 Copy", self._copy_last, bg="#334155", fg=TEXT_MAIN, pady=8).pack(side="left")

        # Right card: SketchUp Auto-Input Settings
        card_su = tk.Frame(mid, bg=BG_CARD, highlightbackground=BORDER, highlightthickness=1, width=355)
        card_su.pack(side="right", fill="y")
        card_su.pack_propagate(False)
        cs = tk.Frame(card_su, bg=BG_CARD)
        cs.pack(fill="both", expand=True, padx=14, pady=10)

        hdr_su = tk.Frame(cs, bg=BG_CARD)
        hdr_su.pack(fill="x", pady=(0, 6))
        tk.Label(hdr_su, text="KẾT NỐI SKETCHUP (NHẬP TỰ ĐỘNG)", bg=BG_CARD, fg=GREEN, font=("Segoe UI", 9, "bold")).pack(
            side="left"
        )

        tk.Checkbutton(
            cs,
            text="Tự động nhập số đo vào SketchUp (VCB)",
            variable=self.var_auto_type,
            command=self._save_and_apply_opts,
            bg=BG_CARD,
            fg=TEXT_MAIN,
            selectcolor=BG_INPUT,
            activebackground=BG_CARD,
            activeforeground=TEXT_MAIN,
            font=("Segoe UI", 9, "bold"),
        ).pack(anchor="w")

        tk.Checkbutton(
            cs,
            text="Chỉ gõ khi cửa sổ SketchUp đang mở (an toàn)",
            variable=self.var_su_only,
            command=self._save_and_apply_opts,
            bg=BG_CARD,
            fg=TEXT_SUB,
            selectcolor=BG_INPUT,
            activebackground=BG_CARD,
            activeforeground=TEXT_MAIN,
            font=("Segoe UI", 9),
        ).pack(anchor="w")

        # Unit + Mode row
        row_u = tk.Frame(cs, bg=BG_CARD)
        row_u.pack(fill="x", pady=(6, 4))
        tk.Label(row_u, text="Đơn vị:", bg=BG_CARD, fg=TEXT_SUB, font=("Segoe UI", 9)).pack(side="left")
        for u in ("mm", "cm", "m"):
            tk.Radiobutton(
                row_u,
                text=u,
                variable=self.var_unit,
                value=u,
                command=self._save_and_apply_opts,
                bg=BG_CARD,
                fg=TEXT_MAIN,
                selectcolor=BG_INPUT,
                activebackground=BG_CARD,
                activeforeground=ACCENT,
                font=("Segoe UI", 9, "bold"),
            ).pack(side="left", padx=(6, 0))

        row_m = tk.Frame(cs, bg=BG_CARD)
        row_m.pack(fill="x", pady=(2, 4))
        tk.Label(row_m, text="Chế độ:", bg=BG_CARD, fg=TEXT_SUB, font=("Segoe UI", 9)).pack(side="left")
        tk.Radiobutton(
            row_m,
            text="1 cạnh",
            variable=self.var_mode,
            value="single",
            command=self._on_mode_change,
            bg=BG_CARD,
            fg=TEXT_MAIN,
            selectcolor=BG_INPUT,
            activebackground=BG_CARD,
            font=("Segoe UI", 9),
        ).pack(side="left", padx=(6, 0))
        tk.Radiobutton(
            row_m,
            text="Chữ nhật (Dài,Rộng)",
            variable=self.var_mode,
            value="rect",
            command=self._on_mode_change,
            bg=BG_CARD,
            fg=TEXT_MAIN,
            selectcolor=BG_INPUT,
            activebackground=BG_CARD,
            font=("Segoe UI", 9),
        ).pack(side="left", padx=(6, 0))

        row_chk = tk.Frame(cs, bg=BG_CARD)
        row_chk.pack(fill="x", pady=(2, 2))
        tk.Checkbutton(
            row_chk,
            text="Tự Enter",
            variable=self.var_enter,
            command=self._save_and_apply_opts,
            bg=BG_CARD,
            fg=TEXT_SUB,
            selectcolor=BG_INPUT,
            activebackground=BG_CARD,
            font=("Segoe UI", 8),
        ).pack(side="left")
        tk.Checkbutton(
            row_chk,
            text="Kèm đuôi (mm/m)",
            variable=self.var_suffix,
            command=self._save_and_apply_opts,
            bg=BG_CARD,
            fg=TEXT_SUB,
            selectcolor=BG_INPUT,
            activebackground=BG_CARD,
            font=("Segoe UI", 8),
        ).pack(side="left", padx=(6, 0))
        tk.Checkbutton(
            row_chk,
            text="Dấu phẩy (,)",
            variable=self.var_comma,
            command=self._save_and_apply_opts,
            bg=BG_CARD,
            fg=TEXT_SUB,
            selectcolor=BG_INPUT,
            activebackground=BG_CARD,
            font=("Segoe UI", 8),
        ).pack(side="left", padx=(6, 0))

        row_off = tk.Frame(cs, bg=BG_CARD)
        row_off.pack(fill="x", pady=(4, 6))
        tk.Label(row_off, text="Bù trừ (+/- mm):", bg=BG_CARD, fg=TEXT_SUB, font=("Segoe UI", 9)).pack(side="left")
        ent_off = tk.Entry(
            row_off,
            textvariable=self.var_offset,
            width=7,
            bg=BG_INPUT,
            fg=TEXT_MAIN,
            insertbackground=TEXT_MAIN,
            relief="flat",
            font=("Consolas", 10),
        )
        ent_off.pack(side="left", padx=(6, 8), ipady=2)
        ent_off.bind("<FocusOut>", lambda e: self._save_and_apply_opts())
        self.lbl_rect_status = tk.Label(row_off, text="", bg=BG_CARD, fg=AMBER, font=("Segoe UI", 8, "bold"))
        self.lbl_rect_status.pack(side="left")

        self._btn(
            cs,
            "🧩 Cài Plugin vào SketchUp 2025",
            self._install_su_plugin,
            bg="#065F46",
            fg="#ECFDF5",
            font=("Segoe UI", 9, "bold"),
            pady=5,
        ).pack(fill="x", pady=(2, 0))

        # === HISTORY & SURVEY CALCULATOR ===
        hist_card = tk.Frame(self.main_frame, bg=BG_CARD, highlightbackground=BORDER, highlightthickness=1)
        hist_card.pack(fill="both", expand=True, pady=(0, 8))
        hc = tk.Frame(hist_card, bg=BG_CARD)
        hc.pack(fill="both", expand=True, padx=12, pady=10)

        h_top = tk.Frame(hc, bg=BG_CARD)
        h_top.pack(fill="x", pady=(0, 6))
        tk.Label(
            h_top,
            text="LỊCH SỬ ĐO HIỆN TRẠNG (Nhấp đúp dòng để nhập lại vào SketchUp)",
            bg=BG_CARD,
            fg=TEXT_SUB,
            font=("Segoe UI", 8, "bold"),
        ).pack(side="left")
        self._btn(h_top, "📤 Xuất CSV (Excel)", self._export_csv, bg="#334155", padx=10, pady=3).pack(side="right", padx=(6, 0))
        self._btn(h_top, "🗑 Xóa hết", self._clear_history, bg="#475569", padx=10, pady=3).pack(side="right")

        cols = ("stt", "time", "label", "mm", "m", "source")
        self.tree = ttk.Treeview(hc, columns=cols, show="headings", height=9)
        self.tree.heading("stt", text="#")
        self.tree.heading("time", text="Giờ")
        self.tree.heading("label", text="Ghi chú hạng mục")
        self.tree.heading("mm", text="mm")
        self.tree.heading("m", text="Mét (m)")
        self.tree.heading("source", text="Nguồn")

        self.tree.column("stt", width=42, anchor="center")
        self.tree.column("time", width=78, anchor="center")
        self.tree.column("label", width=260, anchor="w")
        self.tree.column("mm", width=95, anchor="e")
        self.tree.column("m", width=95, anchor="e")
        self.tree.column("source", width=110, anchor="center")
        self.tree.pack(fill="both", expand=True)
        self.tree.bind("<Double-1>", self._on_tree_double_click)

        # Quick stats bar
        self.lbl_stats = tk.Label(
            hc,
            text="Tổng: 0 lần đo  |  Tổng dài: 0.000 m  |  Diện tích (2 số cuối): -- m²  |  Thể tích (3 số cuối): -- m³",
            bg=BG_CARD,
            fg=ACCENT,
            font=("Segoe UI", 9, "bold"),
        )
        self.lbl_stats.pack(anchor="w", pady=(6, 0))

        # === COMPACT LOG FOOTER ===
        self.lbl_log = tk.Label(
            self.main_frame,
            text="Sẵn sàng. Mẹo: Chọn công cụ Line (L) trong SketchUp → kéo hướng trục → bấm đo trên thước NF-274S!",
            bg=BG_MAIN,
            fg=TEXT_SUB,
            font=("Segoe UI", 8),
            anchor="w",
        )
        self.lbl_log.pack(fill="x")

    def _build_hud_frame(self):
        self.hud_frame = tk.Frame(self.root, bg=BG_CARD, highlightbackground=ACCENT, highlightthickness=1)
        top = tk.Frame(self.hud_frame, bg=BG_CARD)
        top.pack(fill="x", padx=10, pady=(6, 2))
        self.lbl_hud_val = tk.Label(top, text="--- mm", bg=BG_CARD, fg=ACCENT, font=("Consolas", 20, "bold"))
        self.lbl_hud_val.pack(side="left")
        self.lbl_hud_m = tk.Label(top, text="(0.000 m)", bg=BG_CARD, fg=TEXT_SUB, font=("Segoe UI", 10))
        self.lbl_hud_m.pack(side="left", padx=(6, 0))
        self._btn(top, "⬜ Mở rộng", self.toggle_hud_mode, bg="#334155", padx=8, pady=2).pack(side="right")

        bot = tk.Frame(self.hud_frame, bg=BG_CARD)
        bot.pack(fill="x", padx=10, pady=(2, 8))
        self._btn(bot, "⚡ ĐO", self._cmd_measure, bg="#0284C7", fg="#FFFFFF", padx=12, pady=3).pack(side="left", padx=(0, 5))
        self._btn(bot, "🔴 Laser", self.ble_laser_on, bg="#991B1B", fg="#FFFFFF", padx=8, pady=3).pack(side="left", padx=(0, 5))
        tk.Checkbutton(
            bot,
            text="Tự nhập SketchUp",
            variable=self.var_auto_type,
            command=self._save_and_apply_opts,
            bg=BG_CARD,
            fg=GREEN,
            selectcolor=BG_INPUT,
            activebackground=BG_CARD,
            font=("Segoe UI", 8, "bold"),
        ).pack(side="left", padx=(4, 0))
        self.lbl_hud_dot = tk.Label(bot, text="●", bg=BG_CARD, fg=AMBER, font=("Segoe UI", 11, "bold"))
        self.lbl_hud_dot.pack(side="right")

    def toggle_hud_mode(self):
        if not self.hud_mode:
            self.saved_geometry = self.root.geometry()
            self.main_frame.pack_forget()
            self.hud_frame.pack(fill="both", expand=True)
            self.root.minsize(360, 86)
            self.root.geometry("380x92+40+40")
            self.root.attributes("-topmost", True)
            self.hud_mode = True
        else:
            self.hud_frame.pack_forget()
            self.main_frame.pack(fill="both", expand=True, padx=14, pady=12)
            self.root.minsize(720, 600)
            self.root.geometry(self.saved_geometry)
            self.root.attributes("-topmost", self.var_topmost.get())
            self.hud_mode = False

    def _get_offset_mm(self) -> int:
        try:
            return int(self.var_offset.get().strip() or "0")
        except Exception:
            return 0

    def _save_and_apply_opts(self):
        self.cfg.update({
            "last_mac": self.var_mac.get().strip(),
            "auto_type": self.var_auto_type.get(),
            "sketchup_only": self.var_su_only.get(),
            "unit": self.var_unit.get(),
            "include_suffix": self.var_suffix.get(),
            "decimal_comma": self.var_comma.get(),
            "press_enter": self.var_enter.get(),
            "mode": self.var_mode.get(),
            "offset_mm": self._get_offset_mm(),
            "always_on_top": self.var_topmost.get(),
        })
        save_config(self.cfg)
        if not self.hud_mode:
            self.root.attributes("-topmost", self.var_topmost.get())

    def _on_mode_change(self):
        self.pending_rect_mm = None
        self.lbl_rect_status.config(text="")
        self._save_and_apply_opts()

    def _append_log(self, msg: str):
        ts = datetime.datetime.now().strftime("%H:%M:%S")
        self.root.after(0, lambda: self.lbl_log.config(text=f"[{ts}] {msg}"))

    def _on_ble_log(self, msg: str):
        self._append_log(msg)

    def _on_ble_status(self, connected: bool, dev_name: str, msg: str):
        def _upd():
            if connected:
                self.lbl_ble_pill.config(text=f"● BLE: {dev_name} (Đã kết nối)", fg=GREEN)
                self.lbl_hud_dot.config(fg=GREEN)
            else:
                self.lbl_ble_pill.config(text=f"● BLE: {msg}", fg=AMBER)
                self.lbl_hud_dot.config(fg=AMBER)
            self._append_log(msg)
        self.root.after(0, _upd)

    def _on_ble_distance(self, mm: int, raw_hex: str):
        self.root.after(0, lambda: self._handle_new_measurement(mm, self.var_label.get().strip(), "Thước (PC BLE)", True))

    def _on_remote_measure(self, mm: int, label: str, source: str, auto_type: bool):
        self.root.after(0, lambda: self._handle_new_measurement(mm, label or self.var_label.get().strip(), source, auto_type))

    def _on_remote_command(self, cmd: str) -> bool:
        if cmd == "measure":
            self.ble.send_measure()
            return True
        elif cmd == "laser_on":
            self.ble.send_laser_on()
            return True
        elif cmd == "laser_off":
            self.ble.send_laser_off()
            return True
        elif cmd == "state":
            self.ble.send_state()
            return True
        return False

    def _get_state_snapshot(self) -> Dict[str, Any]:
        latest = self.history[-1] if self.history else None
        return {
            "ok": True,
            "app": APP_NAME,
            "version": APP_VERSION,
            "pc": socket.gethostname(),
            "ip": get_local_lan_ip(),
            "port": HTTP_PORT,
            "ble_connected": self.ble.connected,
            "device": self.ble.device_name or self.var_mac.get(),
            "sketchup_running": is_sketchup_running(),
            "seq": self.seq,
            "latest": latest,
            "recent": self.history[-20:],
        }

    def _handle_new_measurement(self, mm: int, label: str, source: str, allow_auto_type: bool):
        offset = self._get_offset_mm()
        eff_mm = max(0, mm + offset)
        self.seq += 1
        self.last_mm = eff_mm
        ts = datetime.datetime.now().strftime("%H:%M:%S")

        entry = {
            "seq": self.seq,
            "time": ts,
            "label": label,
            "raw_mm": mm,
            "mm": eff_mm,
            "cm": round(eff_mm / 10.0, 1),
            "m": round(eff_mm / 1000.0, 3),
            "source": source,
        }
        self.history.append(entry)

        # Update main readout & HUD
        self.lbl_big_val.config(text=f"{eff_mm} mm")
        self.lbl_sub_val.config(text=f"{eff_mm / 1000.0:.3f} m  |  {eff_mm / 10.0:.1f} cm  •  Nguồn: {source}")
        self.lbl_hud_val.config(text=f"{eff_mm} mm")
        self.lbl_hud_m.config(text=f"({eff_mm / 1000.0:.3f} m)")

        # Insert top of table
        self.tree.insert(
            "",
            0,
            values=(self.seq, ts, label or f"Lần đo #{self.seq}", f"{eff_mm}", f"{eff_mm / 1000.0:.3f}", source),
        )
        self._update_stats()

        # Auto-type into SketchUp if enabled
        if allow_auto_type and self.var_auto_type.get():
            self._inject_into_sketchup(eff_mm)

    def _inject_into_sketchup(self, mm: int, force: bool = False):
        if not force and self.var_su_only.get():
            if not is_sketchup_focused():
                exe, _ = get_foreground_process_info()
                self._append_log(f"Nhận {mm} mm — chưa gõ vì bạn đang ở '{exe or 'desktop'}' (bật SketchUp để tự nhập)")
                return

        unit = self.var_unit.get()
        suffix = self.var_suffix.get()
        comma = self.var_comma.get()
        enter = self.var_enter.get()

        if not force and self.var_mode.get() == "rect":
            if self.pending_rect_mm is None:
                self.pending_rect_mm = mm
                s1 = format_dimension(mm, unit, suffix, comma, 0)
                self.lbl_rect_status.config(text=f"Đã lưu Dài={s1} → đo Rộng!")
                self._append_log(f"Chế độ Chữ nhật: Đã lưu cạnh 1 = {s1}, hãy đo cạnh 2...")
                return
            else:
                s1 = format_dimension(self.pending_rect_mm, unit, suffix, comma, 0)
                s2 = format_dimension(mm, unit, suffix, comma, 0)
                self.pending_rect_mm = None
                self.lbl_rect_status.config(text="")
                sep = ";" if comma else ","
                text = f"{s1}{sep}{s2}"
        else:
            text = format_dimension(mm, unit, suffix, comma, 0)

        # Run SendInput in a short background thread so UI stays snappy
        def _do_type():
            send_unicode_string(text, press_enter=enter)
            self._append_log(f"Đã nhập thẳng vào SketchUp: '{text}'" + (" + Enter" if enter else ""))

        threading.Thread(target=_do_type, daemon=True).start()

    def _update_stats(self):
        n = len(self.history)
        total_m = sum(x["mm"] for x in self.history) / 1000.0
        area_str = "--"
        vol_str = "--"
        if n >= 2:
            a = (self.history[-1]["mm"] / 1000.0) * (self.history[-2]["mm"] / 1000.0)
            area_str = f"{a:.3f}"
        if n >= 3:
            v = (self.history[-1]["mm"] / 1000.0) * (self.history[-2]["mm"] / 1000.0) * (self.history[-3]["mm"] / 1000.0)
            vol_str = f"{v:.3f}"
        self.lbl_stats.config(
            text=f"Tổng: {n} lần đo  |  Tổng dài: {total_m:.3f} m  |  Diện tích (2 số cuối): {area_str} m²  |  Thể tích (3 số cuối): {vol_str} m³"
        )

    def _poll_ui(self):
        try:
            if is_sketchup_focused():
                self.lbl_su_pill.config(text="● SketchUp: ĐANG CHỌN (Sẵn sàng tự nhập)", fg=GREEN)
            elif is_sketchup_running():
                self.lbl_su_pill.config(text="● SketchUp: Đang chạy (chuyển sang để nhập)", fg=ACCENT)
            else:
                self.lbl_su_pill.config(text="● SketchUp: Chưa mở", fg=TEXT_SUB)
        except Exception:
            pass
        self.root.after(900, self._poll_ui)

    def _cmd_measure(self):
        self.ble.send_measure()

    def ble_laser_on(self):
        self.ble.send_laser_on()

    def ble_laser_off(self):
        self.ble.send_laser_off()

    def _reconnect_ble(self):
        mac = self.var_mac.get().strip()
        if mac:
            self.ble.connect(mac)
        else:
            self._open_scan_dialog()

    def _open_scan_dialog(self):
        dlg = tk.Toplevel(self.root)
        dlg.title("Quét thước NF-274S Bluetooth")
        dlg.configure(bg=BG_MAIN)
        dlg.geometry("420x300")
        dlg.transient(self.root)

        tk.Label(dlg, text="Đang quét các thước NF27-* xung quanh & đã ghép nối...", bg=BG_MAIN, fg=ACCENT, font=("Segoe UI", 9, "bold")).pack(
            pady=(12, 6)
        )
        lb = tk.Listbox(dlg, bg=BG_INPUT, fg=TEXT_MAIN, font=("Consolas", 10), selectbackground="#0284C7", relief="flat")
        lb.pack(fill="both", expand=True, padx=14, pady=6)

        found_items = []

        def on_found(devs):
            def _fill():
                lb.delete(0, tk.END)
                found_items.clear()
                for mac, name in devs:
                    found_items.append((mac, name))
                    lb.insert(tk.END, f"{name}  [{mac}]")
                if not devs:
                    lb.insert(tk.END, "(Không thấy thước NF27 nào — hãy bật Bluetooth trên thước)")
            dlg.after(0, _fill)

        self.ble.scan_devices(on_found, scan_seconds=4.0)

        def on_select():
            sel = lb.curselection()
            if sel and sel[0] < len(found_items):
                mac, name = found_items[sel[0]]
                self.var_mac.set(mac)
                self._save_and_apply_opts()
                self.ble.connect(mac)
                dlg.destroy()

        btn_f = tk.Frame(dlg, bg=BG_MAIN)
        btn_f.pack(fill="x", padx=14, pady=(4, 12))
        self._btn(btn_f, "Kết nối thước đã chọn", on_select, bg="#0284C7", fg="#FFFFFF").pack(side="right")
        self._btn(btn_f, "Đóng", dlg.destroy, bg="#334155").pack(side="right", padx=(0, 8))

    def _on_tree_double_click(self, event):
        sel = self.tree.selection()
        if not sel:
            return
        vals = self.tree.item(sel[0], "values")
        if not vals:
            return
        try:
            mm = int(vals[3])
            if focus_sketchup_window():
                self._inject_into_sketchup(mm, force=True)
            else:
                self._copy_text(format_dimension(mm, self.var_unit.get(), self.var_suffix.get(), self.var_comma.get(), 0))
                self._append_log(f"Chưa mở SketchUp — đã copy {mm} mm vào clipboard")
        except Exception:
            pass

    def _copy_text(self, s: str):
        self.root.clipboard_clear()
        self.root.clipboard_append(s)

    def _copy_last(self):
        if self.last_mm is None:
            return
        s = format_dimension(self.last_mm, self.var_unit.get(), self.var_suffix.get(), self.var_comma.get(), 0)
        self._copy_text(s)
        self._append_log(f"Đã copy: {s}")

    def _clear_history(self):
        self.history.clear()
        self.seq = 0
        self.pending_rect_mm = None
        for item in self.tree.get_children():
            self.tree.delete(item)
        self._update_stats()

    def _export_csv(self):
        if not self.history:
            messagebox.showinfo(APP_NAME, "Chưa có dữ liệu đo để xuất.")
            return
        path = filedialog.asksaveasfilename(
            defaultextension=".csv",
            filetypes=[("CSV Excel", "*.csv")],
            initialfile=f"DoHienTrang_{datetime.datetime.now().strftime('%Y%m%d_%H%M')}.csv",
        )
        if not path:
            return
        with open(path, "w", newline="", encoding="utf-8-sig") as f:
            w = csv.writer(f)
            w.writerow(["STT", "Gio", "GhiChu", "KhoangCach_mm", "KhoangCach_cm", "KhoangCach_m", "Nguon"])
            for x in self.history:
                w.writerow([x["seq"], x["time"], x["label"], x["mm"], x["cm"], x["m"], x["source"]])
        self._append_log(f"Đã xuất CSV: {path}")
        messagebox.showinfo(APP_NAME, f"Đã xuất bảng đo hiện trạng:\n{path}")

    def _install_su_plugin(self):
        installed = install_sketchup_plugin_files()
        if installed:
            msg = "Đã cài Plugin 'NF-274S Đo Hiện Trạng' vào:\n" + "\n".join(installed) + "\n\nHãy mở lại SketchUp → Extensions → NF-274S Đo Hiện Trạng!"
            messagebox.showinfo(APP_NAME, msg)
        else:
            messagebox.showwarning(APP_NAME, "Không tìm thấy thư mục SketchUp Plugins trên máy này.")

    def _on_close(self):
        self._save_and_apply_opts()
        self.ble.stop()
        self.bridge.stop()
        self.root.destroy()


def main():
    root = tk.Tk()
    NF274SStudioApp(root)
    root.mainloop()


if __name__ == "__main__":
    main()
