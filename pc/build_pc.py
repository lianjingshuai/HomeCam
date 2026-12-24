#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
构建 HomeCam 电脑端 EXE 与安装包（Windows）。

用法（在 pc 目录下）：
    pip install -r requirements.txt
    python build_pc.py              # 构建 EXE + 安装包
    python build_pc.py --exe-only   # 只构建 EXE（不打包安装包）

依赖：
    - PyInstaller / pystray / Pillow（见 requirements.txt）
    - Inno Setup 6（ISCC.exe，仅打包安装包时需要；默认查找 PATH 及常见安装路径）
产物：
    pc/dist/HomeCamPC/HomeCamPC.exe          绿色版（整个文件夹）
    dist/HomeCam-PC-Setup-<版本>.exe          安装包（安装时可选缓存路径/开机自启）
"""
import os
import shutil
import subprocess
import sys

PC_DIR = os.path.dirname(os.path.abspath(__file__))
REPO_ROOT = os.path.dirname(PC_DIR)
DIST_DIR = os.path.join(PC_DIR, "dist")
BUILD_DIR = os.path.join(PC_DIR, "build")
FINAL_DIST = os.path.join(REPO_ROOT, "dist")
VERSION = "1.1.0"
APP_EXE = "HomeCamPC.exe"


def make_icon():
    sys.path.insert(0, PC_DIR)
    from homecam_pc import make_icon_image
    assets = os.path.join(PC_DIR, "assets")
    os.makedirs(assets, exist_ok=True)
    icon = os.path.join(assets, "homecam.ico")
    make_icon_image(256).save(
        icon, sizes=[(16, 16), (24, 24), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)]
    )
    return icon


def find_iscc():
    for cand in (
        shutil.which("ISCC"),
        os.path.expandvars(r"%LOCALAPPDATA%\Programs\Inno Setup 6\ISCC.exe"),
        r"C:\Program Files (x86)\Inno Setup 6\ISCC.exe",
        r"C:\Program Files\Inno Setup 6\ISCC.exe",
    ):
        if cand and os.path.isfile(cand):
            return cand
    return None


def build_exe(icon):
    cmd = [
        sys.executable, "-m", "PyInstaller",
        "--noconfirm", "--clean",
        "--windowed",
        "--name", "HomeCamPC",
        "--onedir",
        "--icon", icon,
        "--hidden-import", "pystray._win32",
        "--version-file", os.path.join(PC_DIR, "version_info.txt"),
        "--distpath", DIST_DIR,
        "--workpath", BUILD_DIR,
        "--specpath", BUILD_DIR,
        os.path.join(PC_DIR, "homecam_pc.py"),
    ]
    print(">>", " ".join(cmd))
    subprocess.check_call(cmd, cwd=PC_DIR)
    exe = os.path.join(DIST_DIR, "HomeCamPC", APP_EXE)
    if not os.path.isfile(exe):
        raise SystemExit("构建失败：未找到 " + exe)
    return exe


def build_installer():
    iscc = find_iscc()
    if not iscc:
        print("未找到 Inno Setup 6 的 ISCC.exe，跳过安装包打包（只生成 EXE）。")
        print("安装 Inno Setup 后重试：winget install JRSoftware.InnoSetup")
        return None
    os.makedirs(FINAL_DIST, exist_ok=True)
    iss = os.path.join(PC_DIR, "installer", "HomeCam.iss")
    print(">>", iscc, iss)
    subprocess.check_call([iscc, iss], cwd=PC_DIR)
    setup = os.path.join(FINAL_DIST, "HomeCam-PC-Setup-%s.exe" % VERSION)
    if not os.path.isfile(setup):
        raise SystemExit("安装包打包失败：未找到 " + setup)
    return setup


def main():
    exe_only = "--exe-only" in sys.argv
    icon = make_icon()
    exe = build_exe(icon)
    print("EXE 产物:", exe)
    if not exe_only:
        setup = build_installer()
        if setup:
            print("安装包产物:", setup)


if __name__ == "__main__":
    main()
