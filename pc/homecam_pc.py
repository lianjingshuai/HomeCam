#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
HomeCam 记录仪 · 电脑端客户端（Windows EXE）
- 内嵌 homecam_server.py 的 HTTP 服务，接收多台手机上传的录像；
- 界面显示电脑端地址（Tailscale IP:端口）、手机列表（在线状态/视频数/音频数/占用）；
- 安装时可选择缓存路径，安装后可在「设置」里修改缓存路径（自动迁移已有录像）；
- 支持开机自启动（写入 HKCU Run，--minimized 启动到系统托盘）；
- 关闭窗口最小化到系统托盘，右键托盘图标可退出。
"""
import ctypes
import os
import re
import shutil
import socket
import subprocess
import sys
import threading
import time
import traceback
import tkinter as tk
from tkinter import filedialog, messagebox, ttk

import homecam_server as srv

APP_TITLE = "HomeCam 记录仪 · 电脑端"
VERSION = srv.VERSION
RUN_KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"
RUN_NAME = "HomeCam"
MUTEX_NAME = "Local\\HomeCamPCClient"


# ---------------- 系统相关工具 ----------------

def _no_window_kwargs():
    if os.name == "nt":
        return {"creationflags": 0x08000000}  # CREATE_NO_WINDOW
    return {}


def detect_tailscale_ip():
    """检测本机 Tailscale IPv4：优先 tailscale CLI，其次遍历网卡地址（100.64.0.0/10）"""
    for exe in ("tailscale", r"C:\Program Files\Tailscale\tailscale.exe",
                r"C:\Program Files (x86)\Tailscale\tailscale.exe"):
        try:
            out = subprocess.check_output(
                [exe, "ip", "-4"], stderr=subprocess.DEVNULL, stdin=subprocess.DEVNULL,
                timeout=4, text=True, **_no_window_kwargs()
            )
            ip = (out or "").strip().splitlines()[0].strip() if (out or "").strip() else ""
            if re.match(r"^\d+\.\d+\.\d+\.\d+$", ip):
                return ip
        except Exception:
            continue
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            parts = ip.split(".")
            if len(parts) == 4 and parts[0] == "100" and 64 <= int(parts[1]) <= 127:
                return ip
    except Exception:
        pass
    return ""


def _autostart_command():
    if getattr(sys, "frozen", False):
        return '"%s" --minimized' % sys.executable
    exe = sys.executable
    pyw = os.path.join(os.path.dirname(exe), "pythonw.exe")
    if os.path.exists(pyw):
        exe = pyw
    return '"%s" "%s" --minimized' % (exe, os.path.abspath(__file__))


def get_autostart():
    if os.name != "nt":
        return False
    try:
        import winreg
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY, 0, winreg.KEY_READ) as k:
            val, _ = winreg.QueryValueEx(k, RUN_NAME)
            return bool(val)
    except Exception:
        return False


def set_autostart(enable):
    if os.name != "nt":
        return
    import winreg
    with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY, 0, winreg.KEY_SET_VALUE) as k:
        if enable:
            winreg.SetValueEx(k, RUN_NAME, 0, winreg.REG_SZ, _autostart_command())
        else:
            try:
                winreg.DeleteValue(k, RUN_NAME)
            except FileNotFoundError:
                pass


def make_icon_image(size=64):
    """运行时生成托盘/窗口图标（蓝底白色摄像机，与手机 App 图标一致）"""
    from PIL import Image, ImageDraw
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    m = max(1, size // 16)
    d.ellipse([m, m, size - m, size - m], fill=(30, 136, 229, 255))
    cx, cy = size // 2, size // 2
    bw, bh = int(size * 0.52), int(size * 0.38)
    x0, y0 = cx - bw // 2, cy - bh // 2
    d.rounded_rectangle([x0, y0, x0 + bw, y0 + bh], radius=size // 12, fill=(255, 255, 255, 255))
    # 顶部取景凸起
    tw = int(bw * 0.34)
    d.rounded_rectangle([cx - tw // 2, y0 - size // 12, cx + tw // 2, y0 + size // 24],
                        radius=size // 24, fill=(255, 255, 255, 255))
    r1 = int(size * 0.15)
    d.ellipse([cx - r1, cy - r1 + size // 24, cx + r1, cy + r1 + size // 24], fill=(30, 136, 229, 255))
    r2 = int(size * 0.075)
    d.ellipse([cx - r2, cy - r2 + size // 24, cx + r2, cy + r2 + size // 24], fill=(255, 255, 255, 255))
    return img


def merge_move(src, dst, errors):
    """把 src 目录内容合并移动到 dst（递归合并子目录；支持跨盘；跳过上传临时文件）"""
    moved = 0
    try:
        os.makedirs(dst, exist_ok=True)
        names = os.listdir(src)
    except OSError as e:
        errors.append("%s: %s" % (src, e))
        return 0
    for n in names:
        if n.startswith(".uploading_"):
            try:
                os.remove(os.path.join(src, n))
            except OSError:
                pass
            continue
        s = os.path.join(src, n)
        d = os.path.join(dst, n)
        try:
            if os.path.isdir(s):
                moved += merge_move(s, d, errors)
            else:
                try:
                    os.replace(s, d)
                except OSError:
                    if os.path.exists(d):
                        try:
                            os.remove(d)
                        except OSError:
                            pass
                    shutil.move(s, d)
                moved += 1
        except OSError as e:
            errors.append("%s: %s" % (s, e))
    try:
        if not os.listdir(src):
            os.rmdir(src)
    except OSError:
        pass
    return moved


def dir_size(path):
    total = 0
    try:
        for root, dirs, files in os.walk(path):
            for f in files:
                try:
                    total += os.path.getsize(os.path.join(root, f))
                except OSError:
                    pass
    except OSError:
        pass
    return total


def fmt_size(b):
    try:
        b = float(b)
    except (TypeError, ValueError):
        return "-"
    if b >= 1024 ** 3:
        return "%.2f GB" % (b / 1024 ** 3)
    if b >= 1024 ** 2:
        return "%.1f MB" % (b / 1024 ** 2)
    if b >= 1024:
        return "%.0f KB" % (b / 1024)
    return "%d B" % int(b)


def fmt_time(ts):
    if not ts:
        return "从未"
    try:
        return time.strftime("%m-%d %H:%M", time.localtime(int(ts)))
    except Exception:
        return "-"


# ---------------- 主界面 ----------------

class HomeCamApp:
    def __init__(self, root, opts):
        self.root = root
        self.opts = opts
        self.data_dir = os.path.abspath(opts.get("data_dir") or srv.default_data_dir())
        os.makedirs(self.data_dir, exist_ok=True)
        cfg = srv.load_config(self.data_dir)
        self.save_dir = os.path.abspath(opts.get("save_dir") or cfg.get("save_dir") or srv.default_save_dir())
        try:
            self.port = int(opts.get("port") or cfg.get("port") or srv.DEFAULT_PORT)
        except (TypeError, ValueError):
            self.port = srv.DEFAULT_PORT
        # 首次运行/参数覆盖时落盘配置，方便下次启动保持一致
        self.cfg = {"port": self.port, "save_dir": self.save_dir, "autostart": get_autostart()}
        try:
            srv.save_config(self.data_dir, self.cfg)
        except OSError:
            pass

        self.server = None
        self.server_error = ""
        self.last_log = ""
        self.ts_ip = ""
        self._ts_at = 0.0
        self._ts_running = False
        self._size_cache = {}
        self._quitting = False
        self.has_tray = False
        self.tray = None
        self._tray_hint_shown = False

        self._build_ui()
        self._setup_tray()
        self.start_server()
        self._tick()
        if opts.get("minimized") and self.has_tray:
            self.root.withdraw()
        self._update_tailscale_async()

    # ---------- 服务 ----------

    def _on_log(self, line):
        self.last_log = line

    def start_server(self):
        self.stop_server()
        try:
            os.makedirs(self.save_dir, exist_ok=True)
        except OSError as e:
            self.server_error = "缓存目录无法创建：%s（%s）" % (self.save_dir, e)
            self.server = None
            return False
        core = srv.HomeCamServer(self.save_dir, self.port, self.data_dir, log_cb=self._on_log)
        try:
            core.start()
            self.server = core
            self.server_error = ""
            core.log("HomeCam 电脑端客户端已启动 (v%s)  端口 %d  缓存 %s  数据 %s" % (
                VERSION, self.port, self.save_dir, self.data_dir))
            return True
        except OSError as e:
            self.server_error = "端口 %d 启动失败：%s" % (self.port, e)
            self.server = None
            return False

    def stop_server(self):
        core = self.server
        self.server = None
        if core is not None:
            try:
                core.stop()
            except Exception:
                pass

    # ---------- 界面 ----------

    def _build_ui(self):
        root = self.root
        root.title("%s v%s" % (APP_TITLE, VERSION))
        root.geometry("920x640")
        root.minsize(820, 560)
        root.protocol("WM_DELETE_WINDOW", self.on_close)
        try:
            style = ttk.Style(root)
            if "vista" in style.theme_names():
                style.theme_use("vista")
            style.configure(".", font=("Microsoft YaHei UI", 10))
            style.configure("Title.TLabel", font=("Microsoft YaHei UI", 16, "bold"))
            style.configure("Addr.TLabel", font=("Consolas", 13, "bold"), foreground="#0D47A1")
            style.configure("Treeview.Heading", font=("Microsoft YaHei UI", 10, "bold"))
        except Exception:
            pass
        try:
            from PIL import ImageTk
            self._icon_img = ImageTk.PhotoImage(make_icon_image(48))
            root.iconphoto(True, self._icon_img)
        except Exception:
            pass

        outer = ttk.Frame(root, padding=(16, 12, 16, 10))
        outer.pack(fill="both", expand=True)

        # 标题行
        head = ttk.Frame(outer)
        head.pack(fill="x")
        ttk.Label(head, text=APP_TITLE, style="Title.TLabel").pack(side="left")
        ttk.Label(head, text="v" + VERSION, foreground="#888888").pack(side="right")
        self.lbl_status = tk.Label(head, text="● 启动中…", font=("Microsoft YaHei UI", 10, "bold"),
                                   fg="#0FA958")
        self.lbl_status.pack(side="right", padx=(0, 14))

        # 电脑端地址卡片
        card = ttk.LabelFrame(outer, text="手机 App 里填写的电脑端地址", padding=(12, 8))
        card.pack(fill="x", pady=(10, 6))
        row = ttk.Frame(card)
        row.pack(fill="x")
        self.lbl_addr = tk.Label(row, text="检测中…", font=("Consolas", 15, "bold"), fg="#0D47A1")
        self.lbl_addr.pack(side="left")
        ttk.Button(row, text="复制地址", width=10, command=self.copy_addr).pack(side="left", padx=(12, 0))
        self.lbl_addr_note = ttk.Label(row, text="", foreground="#777777")
        self.lbl_addr_note.pack(side="left", padx=(12, 0))
        ttk.Label(
            card,
            text="每台手机打开「记录仪」→ 点悬浮窗 → 右上角「设置」→ 填上面的地址并保存即可。多台手机填同一个地址。",
            foreground="#666666"
        ).pack(anchor="w", pady=(4, 0))

        # 缓存目录卡片
        cache_card = ttk.LabelFrame(outer, text="录像缓存目录", padding=(12, 8))
        cache_card.pack(fill="x", pady=(4, 6))
        crow = ttk.Frame(cache_card)
        crow.pack(fill="x")
        self.lbl_save = tk.Label(crow, text="", font=("Microsoft YaHei UI", 10), fg="#222222",
                                 anchor="w", justify="left")
        self.lbl_save.pack(side="left", fill="x", expand=True)
        ttk.Button(crow, text="打开文件夹", width=11, command=self.open_save_dir).pack(side="right")
        ttk.Button(crow, text="修改路径…", width=10, command=self.open_settings).pack(side="right", padx=(0, 6))
        self.lbl_save_note = ttk.Label(cache_card, text="", foreground="#777777")
        self.lbl_save_note.pack(anchor="w", pady=(4, 0))

        # 手机设备列表
        dev_card = ttk.LabelFrame(outer, text="手机设备（多台手机自动登记）", padding=(10, 8))
        dev_card.pack(fill="both", expand=True, pady=(4, 6))
        dbar = ttk.Frame(dev_card)
        dbar.pack(fill="x", pady=(0, 6))
        self.lbl_dev_summary = ttk.Label(dbar, text="共 0 台手机")
        self.lbl_dev_summary.pack(side="left")
        ttk.Button(dbar, text="刷新", width=7, command=self.refresh_devices).pack(side="right")
        ttk.Button(dbar, text="操作记录", width=9, command=self.open_operations).pack(side="right", padx=(0, 6))
        ttk.Button(dbar, text="打开选中手机文件夹", width=18, command=self.open_selected_dir).pack(side="right", padx=(0, 6))
        cols = ("name", "state", "ip", "videos", "audios", "motions", "size", "last", "folder")
        self.tree = ttk.Treeview(dev_card, columns=cols, show="headings", height=10)
        headings = {
            "name": ("设备名称", 140), "state": ("状态", 56), "ip": ("Tailscale IP", 116),
            "videos": ("视频", 52), "audios": ("音频", 52), "motions": ("变动", 52), "size": ("占用", 86),
            "last": ("最后活跃", 96), "folder": ("存储文件夹", 140),
        }
        for c in cols:
            text, width = headings[c]
            self.tree.heading(c, text=text)
            anchor = "w" if c in ("name", "ip", "folder") else "center"
            self.tree.column(c, width=width, anchor=anchor, stretch=(c in ("name", "folder")))
        ys = ttk.Scrollbar(dev_card, orient="vertical", command=self.tree.yview)
        self.tree.configure(yscrollcommand=ys.set)
        self.tree.pack(side="left", fill="both", expand=True)
        ys.pack(side="right", fill="y")
        self.tree.tag_configure("offline", foreground="#9AA0A6")
        self.tree.tag_configure("online", foreground="#111111")
        self.tree.bind("<Double-1>", lambda e: self.open_selected_dir())

        # 底部
        bottom = ttk.Frame(outer)
        bottom.pack(fill="x", pady=(4, 0))
        ttk.Label(
            bottom,
            text="关闭窗口会最小化到系统托盘，后台继续接收录像；右键托盘图标可退出。",
            foreground="#777777"
        ).pack(side="left")
        ttk.Button(bottom, text="退出", width=8, command=self.quit_app).pack(side="right")
        ttk.Button(bottom, text="设置", width=8, command=self.open_settings).pack(side="right", padx=(0, 6))
        self.lbl_log = ttk.Label(outer, text="", foreground="#999999")
        self.lbl_log.pack(fill="x", pady=(2, 0))

    # ---------- 托盘 ----------

    def _setup_tray(self):
        try:
            import pystray

            def on_show(icon=None, item=None):
                self.root.after(0, self.show_window)

            def on_quit(icon=None, item=None):
                self.root.after(0, self.quit_app)

            menu = pystray.Menu(
                pystray.MenuItem("打开主界面", on_show, default=True),
                pystray.MenuItem("退出", on_quit),
            )
            self.tray = pystray.Icon("HomeCam", make_icon_image(64), "HomeCam 记录仪电脑端", menu)
            threading.Thread(target=self.tray.run, name="hc-tray", daemon=True).start()
            self.has_tray = True
        except Exception:
            self.has_tray = False

    def show_window(self):
        try:
            self.root.deiconify()
            self.root.lift()
            self.root.focus_force()
        except Exception:
            pass

    def on_close(self):
        if self.has_tray:
            self.root.withdraw()
            if not self._tray_hint_shown and self.tray is not None:
                self._tray_hint_shown = True
                try:
                    self.tray.notify("HomeCam 仍在后台运行，右键托盘图标可退出。", "HomeCam 记录仪电脑端")
                except Exception:
                    pass
        else:
            self.root.iconify()

    def quit_app(self):
        if self._quitting:
            return
        self._quitting = True
        self.stop_server()
        try:
            if self.tray is not None:
                self.tray.stop()
        except Exception:
            pass
        try:
            self.root.quit()
            self.root.destroy()
        except Exception:
            pass

    # ---------- 定时刷新 ----------

    def _update_tailscale_async(self):
        if self._ts_running:
            return
        self._ts_running = True

        def work():
            ip = detect_tailscale_ip()
            self.ts_ip = ip
            self._ts_at = time.time()
            self._ts_running = False

        threading.Thread(target=work, name="hc-ts", daemon=True).start()

    def _tick(self):
        if self._quitting:
            return
        try:
            now = time.time()
            if not self._ts_running and now - self._ts_at > 20:
                self._update_tailscale_async()
            self._refresh_status()
            self.refresh_devices()
            self.lbl_log.config(text=self.last_log[-140:] if self.last_log else "")
        except Exception:
            pass
        self.root.after(3000, self._tick)

    def _refresh_status(self):
        running = self.server is not None
        if running:
            self.lbl_status.config(text="● 服务运行中", fg="#0FA958")
        else:
            self.lbl_status.config(text="● 服务未运行", fg="#E5484D")
        addr = ("http://%s:%d" % (self.ts_ip, self.port)) if self.ts_ip else "未检测到 Tailscale"
        self.lbl_addr.config(text=addr)
        if self.ts_ip:
            self.lbl_addr_note.config(text="（电脑的 Tailscale IP + 端口 %d）" % self.port)
        else:
            self.lbl_addr_note.config(text="（请先安装并登录 Tailscale）")
        self.lbl_save.config(text=self.save_dir)
        note = ""
        if not running and self.server_error:
            note = "服务未运行：%s —— 可能是端口被占用（旧版服务仍在运行？），点「设置」换端口或关闭旧服务。" % self.server_error
        self.lbl_save_note.config(text=note)

    # ---------- 设备列表 ----------

    def refresh_devices(self):
        core = self.server
        if core is None:
            items = []
        else:
            try:
                items = core.devices()
            except Exception:
                items = []
        selected = set(self.tree.selection())
        now = time.time()
        folders = {x["folder"] for x in items}
        for iid in self.tree.get_children():
            if iid not in folders:
                self.tree.delete(iid)
        for d in items:
            folder = d["folder"]
            size = 0
            cached = self._size_cache.get(folder)
            if cached and now - cached[0] < 12:
                size = cached[1]
            else:
                size = dir_size(os.path.join(self.save_dir, folder))
                self._size_cache[folder] = (now, size)
            values = (
                d.get("name") or folder,
                "在线" if d.get("online") else "离线",
                d.get("ip") or "—",
                d.get("videos", 0),
                d.get("audios", 0),
                d.get("motions", 0),
                fmt_size(size),
                "在线" if d.get("online") else fmt_time(d.get("lastSeen")),
                folder,
            )
            svalues = tuple(str(v) for v in values)
            tags = ("online",) if d.get("online") else ("offline",)
            if self.tree.exists(folder):
                if tuple(self.tree.item(folder, "values")) != svalues:
                    self.tree.item(folder, values=svalues, tags=tags)
            else:
                self.tree.insert("", "end", iid=folder, values=svalues, tags=tags)
        online = sum(1 for d in items if d.get("online"))
        self.lbl_dev_summary.config(
            text="共 %d 台手机 · 在线 %d 台%s" % (
                len(items), online,
                "" if items else "（在手机 App 设置里填上面的电脑端地址后会自动出现）"
            )
        )

    def copy_addr(self):
        addr = ("http://%s:%d" % (self.ts_ip, self.port)) if self.ts_ip else ""
        if not addr:
            messagebox.showwarning(APP_TITLE, "未检测到本机 Tailscale IP，请先安装并登录 Tailscale。")
            return
        try:
            self.root.clipboard_clear()
            self.root.clipboard_append(addr)
            self.root.update()
            self.lbl_addr_note.config(text="已复制到剪贴板")
        except Exception:
            pass

    def open_save_dir(self):
        try:
            os.makedirs(self.save_dir, exist_ok=True)
            if os.name == "nt":
                os.startfile(self.save_dir)
            else:
                subprocess.Popen(["xdg-open", self.save_dir])
        except Exception as e:
            messagebox.showerror(APP_TITLE, "无法打开文件夹：%s" % e)

    def open_selected_dir(self):
        sel = self.tree.selection()
        if not sel:
            messagebox.showinfo(APP_TITLE, "请先在列表里选中一台手机。")
            return
        folder = sel[0]
        path = os.path.join(self.save_dir, folder)
        try:
            os.makedirs(path, exist_ok=True)
            if os.name == "nt":
                os.startfile(path)
            else:
                subprocess.Popen(["xdg-open", path])
        except Exception as e:
            messagebox.showerror(APP_TITLE, "无法打开文件夹：%s" % e)

    # ---------- 操作记录（统一查看所有手机的操作） ----------

    def open_operations(self):
        top = tk.Toplevel(self.root)
        top.title("操作记录 - " + APP_TITLE)
        top.geometry("820x500")
        try:
            top.transient(self.root)
        except Exception:
            pass
        bar = ttk.Frame(top, padding=(12, 10, 12, 6))
        bar.pack(fill="x")
        self._op_count_lbl = ttk.Label(bar, text="加载中…", foreground="#666666")
        self._op_count_lbl.pack(side="left")
        ttk.Button(bar, text="刷新", width=7, command=lambda: load_ops()).pack(side="right")
        frame = ttk.Frame(top, padding=(12, 0, 12, 12))
        frame.pack(fill="both", expand=True)
        cols = ("time", "actor", "target", "action")
        tree = ttk.Treeview(frame, columns=cols, show="headings")
        for c, (txt, w) in {"time": ("时间", 150), "actor": ("操作者", 130), "target": ("目标手机", 120), "action": ("操作", 340)}.items():
            tree.heading(c, text=txt)
            tree.column(c, width=w, anchor="w", stretch=(c == "action"))
        ys = ttk.Scrollbar(frame, orient="vertical", command=tree.yview)
        tree.configure(yscrollcommand=ys.set)
        tree.pack(side="left", fill="both", expand=True)
        ys.pack(side="right", fill="y")

        def load_ops():
            core = self.server
            try:
                items, total = core.read_operations(300, 0) if core is not None else ([], 0)
            except Exception:
                items, total = [], 0
            for iid in tree.get_children():
                tree.delete(iid)
            for it in items:
                t = it.get("time") or ""
                actor = it.get("actor") or ""
                target = it.get("target") or ""
                action = it.get("action") or ""
                detail = it.get("detail") or ""
                tree.insert("", "end", values=(t, actor, target, action + (("（%s）" % detail) if detail else "")))
            self._op_count_lbl.config(text="共 %d 条（最新在前）" % total if total else "暂无操作记录")

        load_ops()

    # ---------- 设置 ----------

    def open_settings(self):
        top = tk.Toplevel(self.root)
        top.title("设置 - " + APP_TITLE)
        top.transient(self.root)
        top.grab_set()
        top.resizable(False, False)
        frame = ttk.Frame(top, padding=(16, 14, 16, 12))
        frame.pack(fill="both", expand=True)

        ttk.Label(frame, text="服务端口").grid(row=0, column=0, sticky="w", pady=(0, 3))
        var_port = tk.StringVar(value=str(self.port))
        ent_port = ttk.Entry(frame, textvariable=var_port, width=10)
        ent_port.grid(row=1, column=0, sticky="w")
        ttk.Label(frame, text="默认 8090（改用新端口后需在 Windows 防火墙放行；手机 App 地址里的端口要一致）",
                  foreground="#777777").grid(row=1, column=1, sticky="w", padx=(10, 0))

        ttk.Label(frame, text="录像缓存路径").grid(row=2, column=0, sticky="w", pady=(12, 3))
        var_dir = tk.StringVar(value=self.save_dir)
        ent_dir = ttk.Entry(frame, textvariable=var_dir, width=64)
        ent_dir.grid(row=3, column=0, columnspan=2, sticky="we")

        def browse():
            d = filedialog.askdirectory(parent=top, initialdir=var_dir.get() or self.save_dir,
                                        title="选择录像缓存路径")
            if d:
                var_dir.set(os.path.abspath(d))

        ttk.Button(frame, text="浏览…", width=8, command=browse).grid(row=3, column=2, sticky="w", padx=(6, 0))
        var_move = tk.BooleanVar(value=True)
        ttk.Checkbutton(frame, text="修改缓存路径时，把原目录里的录像一并迁移到新目录",
                        variable=var_move).grid(row=4, column=0, columnspan=3, sticky="w", pady=(6, 0))

        var_auto = tk.BooleanVar(value=get_autostart())
        ttk.Checkbutton(frame, text="开机自动启动（登录 Windows 后自动在后台运行，最小化到系统托盘）",
                        variable=var_auto).grid(row=5, column=0, columnspan=3, sticky="w", pady=(10, 0))

        ttk.Separator(frame, orient="horizontal").grid(row=6, column=0, columnspan=3, sticky="we", pady=(12, 10))
        info = ttk.Label(
            frame, justify="left",
            text="说明：\n"
                 "· 修改端口或缓存路径后服务会自动重启；\n"
                 "· 缓存路径不能是原目录的子目录（反之亦然），否则只切换路径不迁移文件；\n"
                 "· 数据目录（配置/日志/手机注册表）：%s" % self.data_dir,
            foreground="#666666"
        )
        info.grid(row=7, column=0, columnspan=3, sticky="w")

        btns = ttk.Frame(frame)
        btns.grid(row=8, column=0, columnspan=3, sticky="e", pady=(14, 0))

        def do_save():
            p_text = var_port.get().strip()
            try:
                new_port = int(p_text)
                if not (1 <= new_port <= 65535):
                    raise ValueError
            except ValueError:
                messagebox.showerror(APP_TITLE, "端口必须是 1~65535 的整数。", parent=top)
                return
            new_dir = os.path.abspath(os.path.expandvars(var_dir.get().strip().strip('"')))
            if not var_dir.get().strip():
                messagebox.showerror(APP_TITLE, "缓存路径不能为空。", parent=top)
                return
            old_dir, old_port = self.save_dir, self.port
            dir_changed = os.path.normcase(new_dir) != os.path.normcase(old_dir)
            port_changed = new_port != old_port
            moved = 0
            errors = []
            migrate = False
            if dir_changed:
                try:
                    os.makedirs(new_dir, exist_ok=True)
                except OSError as e:
                    messagebox.showerror(APP_TITLE, "无法创建新缓存路径：\n%s" % e, parent=top)
                    return
                if not os.access(new_dir, os.W_OK):
                    messagebox.showerror(APP_TITLE, "新缓存路径不可写：\n%s" % new_dir, parent=top)
                    return
                old_n = os.path.normcase(old_dir) + os.sep
                new_n = os.path.normcase(new_dir) + os.sep
                nested = new_n.startswith(old_n) or old_n.startswith(new_n)
                if var_move.get() and os.path.isdir(old_dir) and not nested:
                    migrate = True
                    if os.listdir(old_dir):
                        if not messagebox.askyesno(
                            APP_TITLE,
                            "将把原缓存目录中的录像迁移到新目录：\n\n原：%s\n新：%s\n\n继续？" % (old_dir, new_dir),
                            parent=top
                        ):
                            return
                elif nested and os.path.isdir(old_dir):
                    try:
                        if os.listdir(old_dir):
                            messagebox.showinfo(APP_TITLE, "新旧目录存在包含关系，不自动迁移文件；原目录文件保留在原处。", parent=top)
                    except OSError:
                        pass
            if migrate:
                self.stop_server()
                moved = merge_move(old_dir, new_dir, errors)
            # 落盘配置
            self.port = new_port
            self.save_dir = new_dir
            auto_on = bool(var_auto.get())
            try:
                set_autostart(auto_on)
            except Exception as e:
                errors.append("开机自启动设置失败：%s" % e)
            self.cfg = {"port": self.port, "save_dir": self.save_dir, "autostart": auto_on}
            try:
                srv.save_config(self.data_dir, self.cfg)
            except OSError as e:
                errors.append("保存配置失败：%s" % e)
            # 重启服务（端口/目录有变化，或服务原本未运行）
            if port_changed or dir_changed or self.server is None:
                if not self.start_server() and port_changed:
                    # 新端口启动失败：恢复原端口再试
                    msg = self.server_error
                    self.port = old_port
                    self.cfg["port"] = old_port
                    try:
                        srv.save_config(self.data_dir, self.cfg)
                    except OSError:
                        pass
                    self.start_server()
                    messagebox.showerror(APP_TITLE, "新端口无法启动：%s\n已恢复原端口 %d。" % (msg, old_port), parent=top)
                    return
            self._size_cache.clear()
            self.refresh_devices()
            self._refresh_status()
            msg = "已应用设置。"
            if dir_changed:
                msg += "\n新缓存路径：%s" % self.save_dir
                if migrate:
                    msg += "\n已迁移 %d 个文件%s" % (moved, ("；%d 个错误" % len(errors)) if errors else "")
            if errors:
                msg += "\n\n注意：\n" + "\n".join(errors[:5])
            messagebox.showinfo(APP_TITLE, msg, parent=top)
            top.destroy()

        ttk.Button(btns, text="保存并应用", width=12, command=do_save).pack(side="right")
        ttk.Button(btns, text="取消", width=8, command=top.destroy).pack(side="right", padx=(0, 6))

        top.update_idletasks()
        w, h = top.winfo_reqwidth(), top.winfo_reqheight()
        x = self.root.winfo_rootx() + max(0, (self.root.winfo_width() - w) // 2)
        y = self.root.winfo_rooty() + max(0, (self.root.winfo_height() - h) // 2)
        top.geometry("+%d+%d" % (x, y))
        top.focus_force()


# ---------------- 入口 ----------------

def parse_args(argv):
    opts = {"minimized": False, "port": None, "save_dir": None, "data_dir": None}
    i = 0
    while i < len(argv):
        a = argv[i]
        if a == "--minimized":
            opts["minimized"] = True
            i += 1
        elif a in ("--port", "--save-dir", "--data-dir") and i + 1 < len(argv):
            v = argv[i + 1]
            if a == "--port":
                try:
                    opts["port"] = int(v)
                except ValueError:
                    pass
            elif a == "--save-dir":
                opts["save_dir"] = v
            else:
                opts["data_dir"] = v
            i += 2
        elif a in ("-h", "--help"):
            print("用法: HomeCamPC.exe [--minimized] [--port 8090] [--save-dir 目录] [--data-dir 数据目录]")
            sys.exit(0)
        else:
            i += 1
    return opts


_mutex_handle = None


def acquire_single_instance():
    """同一个用户会话只允许运行一个电脑端客户端（防止两个进程抢同一端口/缓存目录）"""
    global _mutex_handle
    if os.name != "nt":
        return True
    try:
        k32 = ctypes.windll.kernel32
        _mutex_handle = k32.CreateMutexW(None, False, MUTEX_NAME)
        if not _mutex_handle:
            return True
        return k32.GetLastError() != 183  # ERROR_ALREADY_EXISTS
    except Exception:
        return True


def main():
    if os.name == "nt":
        try:
            ctypes.windll.shcore.SetProcessDpiAwareness(1)
        except Exception:
            pass
    opts = parse_args(sys.argv[1:])
    if not acquire_single_instance():
        if not opts.get("minimized"):
            try:
                ctypes.windll.user32.MessageBoxW(
                    0, "HomeCam 电脑端已在运行（请在系统托盘查看图标）。", "HomeCam 记录仪电脑端", 0x40
                )
            except Exception:
                pass
        return
    root = None
    try:
        root = tk.Tk()
        HomeCamApp(root, opts)
        root.mainloop()
    except Exception:
        try:
            data_dir = os.path.abspath(opts.get("data_dir") or srv.default_data_dir())
            os.makedirs(data_dir, exist_ok=True)
            with open(os.path.join(data_dir, "error.log"), "a", encoding="utf-8") as f:
                f.write("\n[%s]\n%s\n" % (time.strftime("%Y-%m-%d %H:%M:%S"), traceback.format_exc()))
        except Exception:
            pass
        try:
            if root is not None:
                root.destroy()
            ctypes.windll.user32.MessageBoxW(0, "HomeCam 电脑端启动失败，详情见数据目录 error.log", APP_TITLE, 0x10)
        except Exception:
            pass


if __name__ == "__main__":
    main()
