from __future__ import annotations

import os
import platform
import shutil
import stat
import subprocess
import urllib.request
import zipfile
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, Optional


PLATFORM_TOOLS_URLS = {
    "Windows": "https://dl.google.com/android/repository/platform-tools-latest-windows.zip",
    "Darwin": "https://dl.google.com/android/repository/platform-tools-latest-darwin.zip",
    "Linux": "https://dl.google.com/android/repository/platform-tools-latest-linux.zip",
}


@dataclass
class AdbDeviceInfo:
    serial: str
    state: str  # "device", "unauthorized", "offline", etc.
    model: str = ""
    market_name: str = ""
    device_code: str = ""

    @property
    def is_infinix_note_60_pro(self) -> bool:
        haystack = f"{self.model} {self.market_name} {self.device_code}".upper()
        return "X6878" in haystack or "NOTE 60 PRO" in haystack

    @property
    def friendly_name(self) -> str:
        if self.is_infinix_note_60_pro:
            return "Infinix NOTE 60 Pro"
        if self.market_name.strip():
            return self.market_name.strip()
        if self.model.strip():
            return self.model.strip()
        return "Teléfono Android"


def _subprocess_kwargs() -> dict:
    kwargs: dict = {}
    if platform.system() == "Windows":
        kwargs["creationflags"] = getattr(subprocess, "CREATE_NO_WINDOW", 0x08000000)
    return kwargs


def _adb_exe_name() -> str:
    return "adb.exe" if platform.system() == "Windows" else "adb"


def _cache_dir() -> Path:
    return Path.home() / ".matrixos_installer"


def _cached_adb_path() -> Path:
    return _cache_dir() / "platform-tools" / _adb_exe_name()


def _common_adb_candidates() -> list[Path]:
    sys_name = platform.system()
    home = Path.home()
    candidates: list[Path] = []
    if sys_name == "Darwin":
        candidates.extend([
            Path("/Applications/DroidMirror.app/Contents/Resources/adb"),
            home / "Library/Android/sdk/platform-tools/adb",
            Path("/opt/homebrew/bin/adb"),
            Path("/usr/local/bin/adb"),
        ])
    elif sys_name == "Windows":
        local_app = os.environ.get("LOCALAPPDATA", "")
        if local_app:
            candidates.append(Path(local_app) / "Android/Sdk/platform-tools/adb.exe")
        candidates.extend([
            home / "AppData/Local/Android/Sdk/platform-tools/adb.exe",
            Path("C:/Android/platform-tools/adb.exe"),
            Path("C:/platform-tools/adb.exe"),
        ])
    else:
        candidates.extend([
            home / "Android/Sdk/platform-tools/adb",
            Path("/usr/bin/adb"),
            Path("/usr/local/bin/adb"),
        ])
    return candidates


def find_existing_adb() -> Optional[str]:
    cached = _cached_adb_path()
    if cached.is_file():
        return str(cached)

    which_adb = shutil.which("adb")
    if which_adb and Path(which_adb).is_file():
        return which_adb

    for cand in _common_adb_candidates():
        if cand.is_file():
            return str(cand)

    return None


def ensure_adb_available(
    progress_cb: Optional[Callable[[int, int, str], None]] = None
) -> str:
    existing = find_existing_adb()
    if existing:
        if progress_cb:
            progress_cb(100, 100, "Herramienta de conexión lista")
        return existing

    sys_name = platform.system()
    url = PLATFORM_TOOLS_URLS.get(sys_name)
    if not url:
        raise RuntimeError(f"Sistema operativo no compatible para descarga automática: {sys_name}")

    base_dir = _cache_dir()
    base_dir.mkdir(parents=True, exist_ok=True)
    zip_dest = base_dir / "platform-tools.zip"

    if progress_cb:
        progress_cb(0, 100, "Descargando componente de conexión USB...")

    req = urllib.request.Request(url, headers={"User-Agent": "MatrixOS-Installer/1.0"})
    with urllib.request.urlopen(req, timeout=60) as resp:
        total = int(resp.headers.get("Content-Length") or 0)
        downloaded = 0
        with open(zip_dest, "wb") as fp:
            while True:
                chunk = resp.read(65536)
                if not chunk:
                    break
                fp.write(chunk)
                downloaded += len(chunk)
                if progress_cb:
                    progress_cb(downloaded, total, "Descargando componente de conexión USB...")

    if progress_cb:
        progress_cb(100, 100, "Preparando componente de conexión...")

    with zipfile.ZipFile(zip_dest, "r") as zf:
        zf.extractall(base_dir)

    try:
        zip_dest.unlink()
    except OSError:
        pass

    adb_path = _cached_adb_path()
    if not adb_path.is_file():
        raise RuntimeError("No se encontró adb después de descomprimir platform-tools")

    if sys_name != "Windows":
        for bin_file in adb_path.parent.iterdir():
            if bin_file.is_file():
                try:
                    mode = bin_file.stat().st_mode
                    bin_file.chmod(mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)
                except OSError:
                    pass

    return str(adb_path)


def run_adb(
    adb_path: str,
    args: list[str],
    timeout: float = 30.0,
    serial: Optional[str] = None,
) -> subprocess.CompletedProcess[str]:
    cmd = [adb_path]
    if serial:
        cmd.extend(["-s", serial])
    cmd.extend(args)
    return subprocess.run(
        cmd,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=timeout,
        **_subprocess_kwargs(),
    )


def list_devices(adb_path: str) -> list[AdbDeviceInfo]:
    res = run_adb(adb_path, ["devices"], timeout=10.0)
    if res.returncode != 0:
        return []

    devices: list[AdbDeviceInfo] = []
    for line in res.stdout.splitlines():
        line = line.strip()
        if not line or line.startswith("List of devices"):
            continue
        parts = line.split()
        if len(parts) < 2:
            continue
        serial, state = parts[0], parts[1]
        info = AdbDeviceInfo(serial=serial, state=state)
        if state == "device":
            info.model = _get_prop(adb_path, serial, "ro.product.model")
            info.market_name = _get_prop(adb_path, serial, "ro.product.marketname")
            info.device_code = _get_prop(adb_path, serial, "ro.product.device")
        devices.append(info)
    return devices


def _get_prop(adb_path: str, serial: str, prop: str) -> str:
    try:
        r = run_adb(adb_path, ["shell", "getprop", prop], timeout=5.0, serial=serial)
        if r.returncode == 0:
            return r.stdout.strip()
    except Exception:
        pass
    return ""
