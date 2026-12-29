#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
HomeCam 电脑端服务（Python 3 标准库，无第三方依赖；也由 HomeCam 电脑端 GUI 内嵌运行）

多手机支持（每台手机自动登记，存到 <缓存目录>/<手机>/video 与 <缓存目录>/<手机>/audio）：
  1. 接收手机上传：PUT/POST /upload?name=xxx&device=<手机文件夹>&client=<设备ID>&label=<设备名>&ip=<Tailscale IP>&port=<端口>
     -> 视频 .mp4 存 <缓存目录>/<手机>/video/xxx.mp4；纯音频 .m4a 存 <缓存目录>/<手机>/audio/xxx.m4a
        （不带 client 的旧版客户端按 device 直接存，兼容 v1.0.48）
  2. 手机注册/心跳：GET/POST /register?client=..&device=..&label=..&ip=..&port=..
     -> 返回 {"ok": true, "folder": "<电脑端分配的手机文件夹>"}；重名手机自动加后缀
  3. 手机列表：GET /devices
     -> JSON 数组 [{folder,name,ip,port,client,online,lastSeen,videos,audios}, ...]
        （含已登记的手机 + 磁盘上已有的手机文件夹，App 据此动态显示多手机列表）
  4. 列出某台手机的缓存：GET /files?device=<手机>&type=video|audio（type 默认 video，返回 JSON + X-Total-Count）
  5. 下载/播放：GET /file?name=xxx&device=<手机>&type=video|audio（支持 HTTP Range）
  6. 存活探测：GET /ping -> pong

目录结构：
  缓存目录（安装时可选、安装后可在客户端修改）：
    <缓存目录>/<手机>/video/*.mp4   录像（每分钟一个，带声音）
    <缓存目录>/<手机>/audio/*.m4a   纯音频（每分钟一个）
  数据目录（默认 %APPDATA%\\HomeCam，可用 --data-dir 或 HOMECAM_DATA_DIR 指定）：
    config.json      {save_dir, port, autostart}
    devices.json     手机注册表
    server.log       运行日志
    integrity.jsonl  完整性清单（时间/设备/类型/文件名/大小/SHA-256）

用法（命令行）：
  python homecam_server.py [存储文件夹] [端口]
  python homecam_server.py --save-dir D:\\HomeCam\\videos --port 8090 --data-dir <数据目录>
默认端口 8090。
"""
import hashlib
import json
import os
import re
import shutil
import sys
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

VERSION = "1.1.2"
DEFAULT_PORT = 8090
DEFAULT_DEVICE_PORT = 8080
ONLINE_WINDOW = 90  # 秒：手机注册心跳间隔 15 秒，90 秒内有心跳视为在线

NAME_RE = re.compile(r"^[A-Za-z0-9._-]+$")


def log(msg):
    line = "%s  %s" % (time.strftime("%Y-%m-%d %H:%M:%S"), msg)
    try:
        if sys.stdout is not None:
            sys.stdout.write(line + "\n")
            sys.stdout.flush()
    except Exception:
        pass


def default_data_dir():
    env = os.environ.get("HOMECAM_DATA_DIR")
    if env:
        return os.path.abspath(env)
    if os.name == "nt":
        base = os.environ.get("APPDATA") or os.path.expanduser("~")
        return os.path.join(base, "HomeCam")
    xdg = os.environ.get("XDG_CONFIG_HOME") or os.path.join(os.path.expanduser("~"), ".config")
    return os.path.join(xdg, "homecam")


def default_save_dir():
    env = os.environ.get("HOMECAM_DIR")
    if env:
        return os.path.abspath(env)
    here = os.path.dirname(os.path.abspath(__file__))
    parent = os.path.dirname(here)
    # 旧版统一根目录：<根>/server/homecam_server.py -> <根>/videos
    if os.path.basename(here).lower() == "server" and os.path.basename(parent).lower() == "homecam":
        return os.path.join(parent, "videos")
    return os.path.join(os.path.expanduser("~"), "HomeCam", "videos")


def load_config(data_dir):
    """读取数据目录下的 config.json（不存在/损坏时返回默认值）"""
    cfg = {"port": DEFAULT_PORT, "save_dir": "", "autostart": False}
    path = os.path.join(data_dir, "config.json")
    try:
        with open(path, "r", encoding="utf-8") as f:
            data = json.load(f)
        if isinstance(data, dict):
            p = data.get("port")
            if isinstance(p, int) and 1 <= p <= 65535:
                cfg["port"] = p
            sd = data.get("save_dir")
            if isinstance(sd, str) and sd.strip():
                cfg["save_dir"] = sd.strip()
            cfg["autostart"] = bool(data.get("autostart", False))
    except (OSError, ValueError):
        pass
    return cfg


def save_config(data_dir, cfg):
    os.makedirs(data_dir, exist_ok=True)
    path = os.path.join(data_dir, "config.json")
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(cfg, f, ensure_ascii=False, indent=2)
    os.replace(tmp, path)


def safe_device(name):
    """手机文件夹名校验：字母数字._-，最长 40，不允许 .. / 开头点"""
    if not name:
        return ""
    name = name.strip()
    if not name or len(name) > 40 or name.startswith(".") or ".." in name or not NAME_RE.match(name):
        return None
    return name


def safe_name(name):
    if not name:
        return None
    name = os.path.basename(name.replace("\\", "/"))
    if not name or name.startswith(".") or ".." in name or not NAME_RE.match(name):
        return None
    low = name.lower()
    if not (low.endswith(".mp4") or low.endswith(".m4a")):
        return None
    return name


def kind_of_name(name):
    return "audio" if name.lower().endswith(".m4a") else "video"


def query_kind(qs):
    kind = (qs.get("type") or ["video"])[0].lower()
    if kind in ("audio", "motion"):
        return kind
    return "video"


def count_files(d, ext):
    try:
        return sum(1 for n in os.listdir(d) if not n.startswith(".") and n.lower().endswith(ext))
    except OSError:
        return 0


class DeviceRegistry:
    """手机注册表：client(设备唯一 ID) -> 文件夹，保存到 <data_dir>/devices.json"""

    def __init__(self, data_dir):
        self.path = os.path.join(data_dir, "devices.json")
        self.lock = threading.RLock()
        self.entries = {}
        self._load()

    def _load(self):
        try:
            with open(self.path, "r", encoding="utf-8") as f:
                data = json.load(f)
            if isinstance(data, dict):
                for folder, e in data.items():
                    ok = safe_device(folder)
                    if ok and isinstance(e, dict):
                        e["folder"] = ok
                        self.entries[ok] = e
        except (OSError, ValueError):
            pass

    def _save(self):
        try:
            os.makedirs(os.path.dirname(self.path), exist_ok=True)
            tmp = self.path + ".tmp"
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump(self.entries, f, ensure_ascii=False, indent=1)
            os.replace(tmp, self.path)
        except OSError:
            pass

    def touch(self, client, requested_folder, label, ip, port, save_dir):
        """登记/更新一台手机，返回最终使用的存储文件夹名。"""
        client = (client or "").strip()[:64]
        label = (label or "").strip()[:60]
        ip = (ip or "").strip()[:64]
        try:
            port = int(port)
        except (TypeError, ValueError):
            port = DEFAULT_DEVICE_PORT
        if not (1 <= port <= 65535):
            port = DEFAULT_DEVICE_PORT
        requested = safe_device(requested_folder) or safe_device(label) or "phone"
        with self.lock:
            now = int(time.time())
            entry = None
            if client:
                for e in self.entries.values():
                    if e.get("client") == client:
                        entry = e
                        break
            if entry is not None:
                folder = entry["folder"]
                if label:
                    entry["name"] = label
                if ip:
                    entry["ip"] = ip
                entry["port"] = port
                entry["lastSeen"] = now
            else:
                folder = requested
                cur = self.entries.get(folder)
                if cur is not None and cur.get("client") not in (None, "", client):
                    base = folder[:32]
                    suffix = (client or uuid.uuid4().hex)[:4]
                    cand = base + "-" + suffix
                    i = 2
                    while cand in self.entries and self.entries[cand].get("client") not in (None, "", client):
                        cand = (base + "-" + suffix + "-%d" % i)[:40]
                        i += 1
                    folder = cand
                entry = self.entries.get(folder)
                if entry is None:
                    entry = {"folder": folder, "firstSeen": now}
                if label:
                    entry["name"] = label
                elif not entry.get("name"):
                    entry["name"] = folder
                if ip:
                    entry["ip"] = ip
                entry["port"] = port
                if client:
                    entry["client"] = client
                entry["lastSeen"] = now
                self.entries[folder] = entry
            self._save()
            try:
                for sub in ("video", "audio"):
                    os.makedirs(os.path.join(save_dir, folder, sub), exist_ok=True)
            except OSError:
                pass
            return folder

    def snapshot(self):
        with self.lock:
            return {f: dict(e) for f, e in self.entries.items()}


def list_devices(save_dir, registry):
    """汇总手机列表：注册表 + 磁盘上已有的手机文件夹（含视频/音频数量）"""
    now = int(time.time())
    entries = registry.snapshot() if registry is not None else {}
    out = {}
    for folder, e in entries.items():
        last = int(e.get("lastSeen") or 0)
        out[folder] = {
            "folder": folder,
            "name": e.get("name") or folder,
            "ip": e.get("ip") or "",
            "port": int(e.get("port") or DEFAULT_DEVICE_PORT),
            "client": e.get("client") or "",
            "lastSeen": last,
            "online": bool(last and now - last <= ONLINE_WINDOW),
        }
    try:
        for n in os.listdir(save_dir):
            p = os.path.join(save_dir, n)
            if n.startswith(".") or not os.path.isdir(p) or not safe_device(n):
                continue
            if n not in out:
                out[n] = {
                    "folder": n, "name": n, "ip": "", "port": DEFAULT_DEVICE_PORT,
                    "client": "", "lastSeen": 0, "online": False,
                }
    except OSError:
        pass
    for folder, item in out.items():
        item["videos"] = count_files(os.path.join(save_dir, folder, "video"), ".mp4")
        item["audios"] = count_files(os.path.join(save_dir, folder, "audio"), ".m4a")
        item["motions"] = count_files(os.path.join(save_dir, folder, "motion"), ".mp4")
    return sorted(
        out.values(),
        key=lambda x: (0 if x.get("online") else 1, (x.get("name") or x.get("folder")).lower()),
    )


class HomeCamServer:
    """电脑端服务核心：可由 GUI 内嵌启动，也可命令行独立运行"""

    def __init__(self, save_dir=None, port=None, data_dir=None, log_cb=None):
        self.data_dir = os.path.abspath(data_dir or default_data_dir())
        os.makedirs(self.data_dir, exist_ok=True)
        cfg = load_config(self.data_dir)
        self.save_dir = os.path.abspath(save_dir or cfg.get("save_dir") or default_save_dir())
        try:
            self.port = int(port or cfg.get("port") or DEFAULT_PORT)
        except (TypeError, ValueError):
            self.port = DEFAULT_PORT
        self.registry = DeviceRegistry(self.data_dir)
        self.log_path = os.path.join(self.data_dir, "server.log")
        self.integrity_path = os.path.join(self.data_dir, "integrity.jsonl")
        self.oplog_path = os.path.join(self.data_dir, "operations.jsonl")
        self._log_lock = threading.Lock()
        self._integrity_lock = threading.Lock()
        self._oplog_lock = threading.Lock()
        self._log_cb = log_cb
        self.httpd = None
        self.thread = None
        self.started_at = 0
        self.stopping = False

    # ---------- 操作记录（统一记录哪台手机对哪台手机做了什么） ----------

    def append_operation(self, actor, actor_id, target, target_id, action, detail="", ts=None):
        now_ms = int(time.time() * 1000)
        try:
            ts_ms = int(float(ts)) if ts not in (None, "") else now_ms
        except (TypeError, ValueError):
            ts_ms = now_ms
        # 客户端时钟明显异常时用服务器时间兜底（允许几小时误差）
        if ts_ms < 1_000_000_000_000 or ts_ms > now_ms + 6 * 3600 * 1000:
            ts_ms = now_ms
        rec = {
            "ts": ts_ms,
            "time": time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(ts_ms / 1000.0)),
            "actor": (actor or "").strip()[:60] or "未知设备",
            "actorId": (actor_id or "").strip()[:40],
            "target": (target or "").strip()[:60],
            "targetId": (target_id or "").strip()[:60],
            "action": (action or "").strip()[:120],
            "detail": (detail or "").strip()[:200],
        }
        try:
            with self._oplog_lock:
                if os.path.exists(self.oplog_path) and os.path.getsize(self.oplog_path) > 5 * 1024 * 1024:
                    try:
                        os.replace(self.oplog_path, self.oplog_path + ".old")
                    except OSError:
                        pass
                with open(self.oplog_path, "a", encoding="utf-8") as f:
                    f.write(json.dumps(rec, ensure_ascii=False) + "\n")
        except OSError as e:
            self.log("[oplog error] %s" % e)
            return None
        self.log("[oplog] %s -> %s : %s" % (rec["actor"], rec["target"] or "-", rec["action"]))
        return rec

    def read_operations(self, limit=200, offset=0):
        try:
            with self._oplog_lock:
                if not os.path.exists(self.oplog_path):
                    return [], 0
                with open(self.oplog_path, "r", encoding="utf-8", errors="ignore") as f:
                    lines = f.readlines()
        except OSError:
            return [], 0
        records = []
        for line in reversed(lines):
            line = line.strip()
            if not line:
                continue
            try:
                records.append(json.loads(line))
            except ValueError:
                continue
        total = len(records)
        try:
            offset = max(0, int(offset))
            limit = max(0, int(limit))
        except (TypeError, ValueError):
            offset, limit = 0, 200
        page = records[offset:offset + limit] if limit > 0 else records[offset:]
        return page, total

    # ---------- 日志 / 完整性清单 ----------

    def log(self, msg):
        line = "%s  %s" % (time.strftime("%Y-%m-%d %H:%M:%S"), msg)
        try:
            if os.path.exists(self.log_path) and os.path.getsize(self.log_path) > 5 * 1024 * 1024:
                os.replace(self.log_path, self.log_path + ".old")
        except OSError:
            pass
        try:
            with self._log_lock:
                with open(self.log_path, "a", encoding="utf-8") as f:
                    f.write(line + "\n")
        except OSError:
            pass
        cb = self._log_cb
        if cb:
            try:
                cb(line)
            except Exception:
                pass

    def append_integrity(self, device, kind, name, size, sha256):
        line = json.dumps(
            {
                "time": time.strftime("%Y-%m-%d %H:%M:%S"),
                "device": device,
                "kind": kind,
                "name": name,
                "size": size,
                "sha256": sha256,
            },
            ensure_ascii=False,
        ) + "\n"
        try:
            with self._integrity_lock:
                with open(self.integrity_path, "a", encoding="utf-8") as f:
                    f.write(line)
        except OSError:
            pass

    # ---------- 目录 ----------

    def migrate_legacy(self, device):
        """旧版把 mp4 直接放在 <device>/ 下：挪进 <device>/video/（幂等，失败不影响服务）"""
        base = os.path.join(self.save_dir, device)
        video = os.path.join(base, "video")
        try:
            names = os.listdir(base)
        except OSError:
            return
        for n in names:
            if n.startswith(".") or not n.lower().endswith(".mp4"):
                continue
            p = os.path.join(base, n)
            if not os.path.isfile(p):
                continue
            try:
                os.makedirs(video, exist_ok=True)
                dst = os.path.join(video, n)
                if not os.path.exists(dst):
                    shutil.move(p, dst)
            except OSError:
                pass

    def kind_dir(self, device, kind="video", create=False):
        """kind: 'video' -> <device>/video，'audio' -> <device>/audio，'motion' -> <device>/motion；device 为空 -> save_dir"""
        if not device:
            return self.save_dir
        d = safe_device(device)
        if d is None:
            return None
        base = os.path.join(self.save_dir, d)
        path = os.path.join(base, kind) if kind in ("video", "audio", "motion") else base
        if create:
            try:
                os.makedirs(os.path.join(base, "video"), exist_ok=True)
                os.makedirs(os.path.join(base, "audio"), exist_ok=True)
                os.makedirs(os.path.join(base, "motion"), exist_ok=True)
                self.migrate_legacy(d)
            except OSError:
                pass
        return path

    def cleanup_stale_uploads(self):
        """启动时清理上次异常残留的 .uploading_* 临时文件（被占用的跳过，下次再试）"""
        try:
            for root, dirs, files in os.walk(self.save_dir):
                for n in files:
                    if n.startswith(".uploading_"):
                        try:
                            os.remove(os.path.join(root, n))
                        except OSError:
                            pass
        except OSError:
            pass

    # ---------- 启停 ----------

    def start(self):
        self.stopping = False
        os.makedirs(self.save_dir, exist_ok=True)
        try:
            for n in os.listdir(self.save_dir):
                p = os.path.join(self.save_dir, n)
                if os.path.isdir(p) and safe_device(n):
                    self.migrate_legacy(n)
        except OSError:
            pass
        self.cleanup_stale_uploads()
        self.httpd = HomeCamHTTPServer(("0.0.0.0", self.port), Handler, self)
        self.started_at = time.time()
        self.thread = threading.Thread(
            target=self.httpd.serve_forever, kwargs={"poll_interval": 0.3}, name="homecam-http", daemon=True
        )
        self.thread.start()

    def stop(self):
        self.stopping = True
        h = self.httpd
        self.httpd = None
        if h is not None:
            try:
                h.shutdown()
            except Exception:
                pass
            try:
                h.server_close()
            except Exception:
                pass
        t = self.thread
        self.thread = None
        if t is not None:
            try:
                t.join(timeout=3)
            except Exception:
                pass

    # ---------- 手机列表 ----------

    def devices(self):
        return list_devices(self.save_dir, self.registry)


class HomeCamHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, addr, handler, core):
        self.core = core
        super().__init__(addr, handler)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    # 连接空闲/读取超时：半开连接（手机信号断了）60 秒后自动断开，避免线程卡死、留下 0 字节 .uploading_ 临时文件
    timeout = 60

    @property
    def core(self):
        return self.server.core

    def log_message(self, fmt, *args):
        self.core.log(fmt % args)

    def _send_json(self, obj, code=200):
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)

    def _send_text(self, text, code=200, headers=None):
        body = text.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        if headers:
            for k, v in headers.items():
                self.send_header(k, str(v))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)

    # ---------------- GET ----------------

    def do_GET(self):
        u = urlparse(self.path)
        path = u.path
        qs = parse_qs(u.query)
        dev = (qs.get("device") or [""])[0]
        if path == "/ping":
            self._send_text("pong")
        elif path == "/status":
            self._send_json(
                {
                    "app": "HomeCam",
                    "version": VERSION,
                    "port": self.core.port,
                    "save_dir": self.core.save_dir,
                    "devices": len(self.core.devices()),
                    "uptime": int(time.time() - self.core.started_at) if self.core.started_at else 0,
                }
            )
        elif path == "/register":
            self._handle_register(qs)
        elif path == "/devices":
            self._send_json(self.core.devices())
        elif path == "/oplog":
            actor = (qs.get("actor") or [""])[0]
            action = (qs.get("action") or [""])[0]
            if not actor.strip() or not action.strip():
                self._send_text("bad oplog", 400)
                return
            rec = self.core.append_operation(
                actor, (qs.get("actorId") or [""])[0],
                (qs.get("target") or [""])[0], (qs.get("targetId") or [""])[0],
                action, (qs.get("detail") or [""])[0], (qs.get("ts") or [""])[0],
            )
            if rec is None:
                self._send_text("oplog write error", 500)
                return
            self._send_json({"ok": True, "operation": rec})
        elif path == "/operations":
            try:
                limit = max(1, min(1000, int((qs.get("limit") or ["200"])[0])))
            except ValueError:
                limit = 200
            try:
                offset = max(0, int((qs.get("offset") or ["0"])[0]))
            except ValueError:
                offset = 0
            items, total = self.core.read_operations(limit, offset)
            self._send_json({"ok": True, "total": total, "items": items})
        elif path == "/files":
            kind = query_kind(qs)
            d = self.core.kind_dir(dev, kind, create=True)
            if d is None:
                self._send_text("bad device", 400)
                return
            try:
                offset = max(0, int((qs.get("offset") or ["0"])[0]))
            except ValueError:
                offset = 0
            try:
                limit = max(0, int((qs.get("limit") or ["0"])[0]))
            except ValueError:
                limit = 0
            body, total = self._files_json(d, offset, limit, kind)
            self._send_text(body, 200, {"X-Total-Count": total})
        elif path == "/file":
            kind = query_kind(qs)
            d = self.core.kind_dir(dev, kind)
            if d is None:
                self._send_text("bad device", 400)
                return
            name = safe_name((qs.get("name") or [""])[0])
            if not name:
                self._send_text("bad name", 400)
                return
            self._serve_file(d, name)
        else:
            self._send_text("not found", 404)

    def do_HEAD(self):
        u = urlparse(self.path)
        if u.path == "/file":
            qs = parse_qs(u.query)
            d = self.core.kind_dir((qs.get("device") or [""])[0], query_kind(qs))
            if d is None:
                self._send_text("bad device", 400)
                return
            name = safe_name((qs.get("name") or [""])[0])
            if not name:
                self._send_text("bad name", 400)
                return
            self._serve_file(d, name, head_only=True)
        else:
            self._send_text("ok")

    def _files_json(self, base_dir, offset=0, limit=0, kind="video"):
        """按文件名倒序（最新的在前）分页列出：limit=0 表示全部；返回 (json, total)"""
        ext = ".m4a" if kind == "audio" else ".mp4"
        names = []
        try:
            for n in os.listdir(base_dir):
                if n.lower().endswith(ext) and not n.startswith("."):
                    names.append(n)
        except FileNotFoundError:
            pass
        names.sort(reverse=True)
        total = len(names)
        if limit and limit > 0:
            page = names[offset:offset + limit]
        else:
            page = names[offset:] if offset else names
        out = []
        for n in page:
            p = os.path.join(base_dir, n)
            try:
                st = os.stat(p)
            except OSError:
                continue
            out.append({"name": n, "size": st.st_size, "mtime": int(st.st_mtime)})
        return json.dumps(out, ensure_ascii=False), total

    def _serve_file(self, base_dir, name, head_only=False):
        p = os.path.join(base_dir, name)
        if not os.path.isfile(p):
            self._send_text("not found", 404)
            return
        total = os.path.getsize(p)
        start, end = 0, total - 1
        partial = False
        rng = self.headers.get("Range")
        if rng and rng.startswith("bytes="):
            spec = rng[len("bytes="):].split(",")[0].strip()
            try:
                if spec.startswith("-"):
                    n = int(spec[1:])
                    start = max(0, total - n)
                    end = total - 1
                else:
                    a, _, b = spec.partition("-")
                    start = int(a) if a else 0
                    end = int(b) if b else total - 1
                start = max(0, start)
                end = min(total - 1, end) if total > 0 else 0
                if end < start:
                    end = start
                partial = True
            except Exception:
                start, end, partial = 0, total - 1, False
        length = (end - start + 1) if total > 0 else 0
        self.send_response(206 if partial else 200)
        self.send_header("Content-Type", "audio/mp4" if name.lower().endswith(".m4a") else "video/mp4")
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(length))
        if partial:
            self.send_header("Content-Range", "bytes %d-%d/%d" % (start, end, total))
        self.send_header("Connection", "close")
        self.end_headers()
        if head_only or length <= 0:
            return
        try:
            with open(p, "rb") as f:
                f.seek(start)
                remain = length
                while remain > 0:
                    chunk = f.read(min(64 * 1024, remain))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    remain -= len(chunk)
        except (BrokenPipeError, ConnectionResetError):
            pass

    # ---------------- 注册 / 心跳 ----------------

    def _handle_register(self, qs):
        core = self.core
        client = (qs.get("client") or [""])[0].strip()
        req_dev = (qs.get("device") or [""])[0].strip()
        label = (qs.get("label") or [""])[0].strip()
        ip = (qs.get("ip") or [""])[0].strip() or self.client_address[0]
        port = (qs.get("port") or [""])[0]
        if client:
            folder = core.registry.touch(client, req_dev or label, label, ip, port, core.save_dir)
        else:
            folder = safe_device(req_dev) or safe_device(label) or "phone"
        self._send_json({"ok": True, "folder": folder})

    # ---------------- PUT / POST：上传 ----------------

    def do_PUT(self):
        self._handle_upload()

    def do_POST(self):
        u = urlparse(self.path)
        if u.path == "/register":
            self._handle_register(parse_qs(u.query))
            return
        self._handle_upload()

    def _handle_upload(self):
        core = self.core
        u = urlparse(self.path)
        if u.path != "/upload":
            self._send_text("not found", 404)
            return
        qs = parse_qs(u.query)
        name = safe_name((qs.get("name") or [""])[0])
        if not name:
            self._send_text("bad name", 400)
            return
        try:
            length = int(self.headers.get("Content-Length", ""))
        except ValueError:
            self._send_text("need Content-Length", 411)
            return
        if length < 0:
            self._send_text("bad length", 400)
            return
        client = (qs.get("client") or [""])[0].strip()
        req_dev = (qs.get("device") or [""])[0].strip()
        label = (qs.get("label") or [""])[0].strip()
        ip = (qs.get("ip") or [""])[0].strip() or self.client_address[0]
        port = (qs.get("port") or [""])[0]
        if client:
            # 新版 App：按 client 解析电脑端分配的手机文件夹（重名手机自动区分，旧文件按文件夹保留）
            dev = core.registry.touch(client, req_dev or label, label, ip, port, core.save_dir)
        else:
            # 旧版 App（v1.0.48 及更早，不带 client）：直接按 device 参数存，不做注册表登记
            dev = safe_device(req_dev) if req_dev else ""
            if req_dev and dev is None:
                self._send_text("bad device", 400)
                return
        kind = query_kind(qs) if (qs.get("type") or [""])[0].lower() == "motion" else kind_of_name(name)
        if kind == "motion" and not name.lower().endswith(".mp4"):
            kind = kind_of_name(name)
        sdir = core.kind_dir(dev, kind, create=True)
        if sdir is None:
            self._send_text("bad device", 400)
            return
        os.makedirs(sdir, exist_ok=True)
        dst = os.path.join(sdir, name)
        # 每次上传用唯一的临时文件名：避免某个旧 .uploading_ 临时文件被其他程序占用后
        # 每次重试都卡在同一个文件上（WinError 32）导致永久上传失败
        tmp = os.path.join(sdir, ".uploading_%s_%s" % (uuid.uuid4().hex[:8], name))
        got = 0
        hasher = hashlib.sha256()
        try:
            with open(tmp, "wb") as f:
                remain = length
                while remain > 0:
                    chunk = self.rfile.read(min(256 * 1024, remain))
                    if not chunk:
                        break
                    f.write(chunk)
                    hasher.update(chunk)
                    got += len(chunk)
                    remain -= len(chunk)
            if got != length:
                try:
                    os.remove(tmp)
                except OSError:
                    pass
                self._send_text("incomplete %d/%d" % (got, length), 400)
                return
            digest = hasher.hexdigest()
            want = (self.headers.get("X-Content-Sha256") or "").strip().lower()
            if want and want != digest:
                core.log("[upload hash mismatch] %s -> %s want=%s got=%s" % (name, sdir, want, digest))
                try:
                    os.remove(tmp)
                except OSError:
                    pass
                self._send_text("sha256 mismatch", 400)
                return
            last_err = None
            for _ in range(3):
                try:
                    os.replace(tmp, dst)
                    last_err = None
                    break
                except OSError as e:
                    last_err = e
                    time.sleep(0.2)
            if last_err is not None:
                raise last_err
            core.log("[uploaded] %s  (%.1f MB)  sha256=%s  ->  %s" % (name, got / 1048576.0, digest, sdir))
            core.append_integrity(dev, kind, name, got, digest)
            self._send_text("OK")
        except Exception as e:
            core.log("[upload error] %s -> %s : %s" % (name, sdir, e))
            try:
                if os.path.exists(tmp):
                    os.remove(tmp)
            except OSError:
                pass
            self._send_text("error: %s" % e, 500)


def main():
    args = sys.argv[1:]
    save_dir = ""
    data_dir = None
    port_arg = None
    pos = []
    i = 0
    while i < len(args):
        a = args[i]
        if a in ("--save-dir", "--data-dir", "--port") and i + 1 < len(args):
            v = args[i + 1]
            if a == "--save-dir":
                save_dir = v
            elif a == "--data-dir":
                data_dir = v
            else:
                try:
                    port_arg = int(v)
                except ValueError:
                    pass
            i += 2
            continue
        if a in ("-h", "--help"):
            print("用法: homecam_server.py [录像目录] [端口] [--save-dir 目录] [--port 端口] [--data-dir 数据目录]")
            return
        pos.append(a)
        i += 1
    if len(pos) > 0 and pos[0].strip():
        save_dir = pos[0]
    if len(pos) > 1:
        try:
            port_arg = int(pos[1])
        except ValueError:
            pass
    ddir = data_dir or default_data_dir()
    cfg = load_config(ddir)
    final_save = save_dir or cfg.get("save_dir") or default_save_dir()
    final_port = port_arg or cfg.get("port") or DEFAULT_PORT
    core = HomeCamServer(save_dir=final_save, port=final_port, data_dir=ddir)
    try:
        core.start()
    except OSError as e:
        print("启动失败：端口 %d 无法监听：%s" % (final_port, e))
        sys.exit(1)
    core.log("=" * 56)
    core.log("HomeCam 电脑端服务已启动 (v%s)" % VERSION)
    core.log("  视频/音频保存文件夹: %s" % core.save_dir)
    core.log("  （每台手机: <手机>/video/*.mp4 与 <手机>/audio/*.m4a）")
    core.log("  数据目录:       %s" % core.data_dir)
    core.log("  监听端口:       %d" % core.port)
    core.log("  浏览器测试:     http://127.0.0.1:%d/ping" % core.port)
    core.log("  （手机 App 里填的电脑端地址 = http://<本机Tailscale IP>:%d）" % core.port)
    core.log("=" * 56)
    try:
        while True:
            time.sleep(1)
    except KeyboardInterrupt:
        core.log("已停止")
    finally:
        core.stop()


if __name__ == "__main__":
    main()
