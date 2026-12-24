#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
HomeCam 局域网安装包下载服务（只绑定本机 Tailscale IP，Tailscale 内网设备可访问）

用法：
    python tools/serve_tailscale.py [目录] [端口]
      - 目录默认：仓库根目录下的 dist（放 APK / 安装包）
      - 端口默认：8888

功能：
    - 自动检测本机 Tailscale IPv4（100.64.0.0/10）并只绑定该地址，不会暴露到公共 WiFi/局域网
    - 启动后打印目录中每个安装包的下载地址（手机浏览器打开或生成二维码扫码即可下载）
    - 可选：如果本机 Python 装过 segno（pip install segno），会为 APK/EXE 自动生成
      小尺寸二维码 <文件名>-qr.png 放到同目录（未安装 segno 时跳过，不影响下载）
"""
import os
import socket
import subprocess
import sys
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer

DEFAULT_PORT = 8888


def tailscale_ip():
    """检测本机 Tailscale IPv4：优先 tailscale CLI，其次遍历网卡地址（100.64.0.0/10）"""
    for exe in ("tailscale", r"C:\Program Files\Tailscale\tailscale.exe",
                r"C:\Program Files (x86)\Tailscale\tailscale.exe"):
        try:
            kw = {}
            if os.name == "nt":
                kw["creationflags"] = 0x08000000  # CREATE_NO_WINDOW
            out = subprocess.check_output(
                [exe, "ip", "-4"], stderr=subprocess.DEVNULL, stdin=subprocess.DEVNULL,
                timeout=4, text=True, **kw
            )
            ip = (out or "").strip().splitlines()[0].strip() if (out or "").strip() else ""
            parts = ip.split(".")
            if len(parts) == 4 and parts[0] == "100" and 64 <= int(parts[1]) <= 127:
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


def make_qr(url, out, scale=5):
    try:
        import segno
    except Exception:
        return None
    q = segno.make(url, error="m")
    q.save(out, scale=scale, border=2)
    return q.symbol_size(scale=scale, border=2)


class Handler(SimpleHTTPRequestHandler):
    def log_message(self, fmt, *args):
        try:
            sys.stdout.write("%s  %s\n" % (self.log_date_time_string(), fmt % args))
            sys.stdout.flush()
        except Exception:
            pass


def main():
    here = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    args = [a for a in sys.argv[1:] if not a.startswith("-")]
    root = os.path.abspath(args[0]) if len(args) > 0 else os.path.join(here, "dist")
    port = DEFAULT_PORT
    if len(args) > 1:
        try:
            port = int(args[1])
        except ValueError:
            pass
    if not os.path.isdir(root):
        print("目录不存在:", root)
        sys.exit(1)
    ip = tailscale_ip()
    if not ip:
        print("未检测到本机 Tailscale IP，请先安装并登录 Tailscale。")
        sys.exit(1)

    def factory(*a, **kw):
        kw["directory"] = root
        return Handler(*a, **kw)

    srv = ThreadingHTTPServer((ip, port), factory)
    srv.daemon_threads = True
    print("HomeCam 局域网下载服务已启动（仅 Tailscale 内网可访问）")
    print("  目录:", root)
    print("  监听: http://%s:%d/" % (ip, port))
    try:
        names = sorted(os.listdir(root))
    except OSError:
        names = []
    for n in names:
        p = os.path.join(root, n)
        if not os.path.isfile(p) or n.startswith(".") or n.endswith("-qr.png"):
            continue
        url = "http://%s:%d/%s" % (ip, port, n)
        print("  -", url)
        if n.lower().endswith((".apk", ".exe", ".zip")):
            out = os.path.join(root, os.path.splitext(n)[0] + "-qr.png")
            size = make_qr(url, out)
            if size:
                print("      二维码:", out, size)
    print("按 Ctrl+C 停止")
    sys.stdout.flush()
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        srv.server_close()


if __name__ == "__main__":
    main()
