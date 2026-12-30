from __future__ import annotations

import platform
import re
import subprocess
import threading
import time
from typing import Any, Optional

from adb_manager import AdbDeviceInfo, ensure_adb_available, find_existing_adb, run_adb
from matrix_workflow import (
    PACKAGE_NAME,
    check_daemon_alive,
    inspect_embedded_apk,
    pick_primary_device,
)


def get_os_info() -> dict[str, str]:
    sys_name = platform.system()
    if sys_name == "Darwin":
        ver = platform.mac_ver()[0] or platform.release()
        arch = platform.machine()
        label = f"macOS {ver}".strip() + (f" ({arch})" if arch else "")
        return {"system": "Darwin", "label": label}
    if sys_name == "Windows":
        rel = platform.release()
        try:
            build = int(platform.version().split(".")[-1])
            if rel == "10" and build >= 22000:
                rel = "11"
        except Exception:
            pass
        return {"system": "Windows", "label": f"Windows {rel}"}
    pretty = ""
    try:
        with open("/etc/os-release", "r", encoding="utf-8") as fp:
            for line in fp:
                if line.startswith("PRETTY_NAME="):
                    pretty = line.split("=", 1)[1].strip().strip('"')
                    break
    except OSError:
        pass
    return {"system": sys_name or "Linux", "label": pretty or f"Linux ({platform.release()})"}


def _windows_driver_probe() -> dict[str, Any]:
    flags = getattr(subprocess, "CREATE_NO_WINDOW", 0x08000000)
    keywords = ("android", "adb", "qualcomm", "infinix", "transsion", "mtp", "composite")
    try:
        r = subprocess.run(
            ["pnputil", "/enum-devices", "/problem"],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=4.0,
            creationflags=flags,
        )
        if r.returncode == 0 and r.stdout:
            for line in r.stdout.splitlines():
                low = line.lower()
                if any(k in low for k in keywords):
                    return {
                        "status": "warning",
                        "needs_driver": True,
                        "label": "Falta driver USB en Windows",
                        "detail": line.strip(),
                        "help_url": "ms-settings:windowsupdate-optionalupdates",
                        "guide_url": "https://developer.android.com/studio/run/win-usb",
                    }
    except Exception:
        pass
    return {
        "status": "ok",
        "needs_driver": False,
        "label": "Sin problemas de drivers detectados",
        "detail": "",
        "help_url": "",
        "guide_url": "",
    }


def _probe_deep_phone_info(adb_path: str, serial: str) -> dict[str, Any]:
    android_ver = ""
    battery_pct: Optional[int] = None
    installed = False
    daemon_active = False

    try:
        r_ver = run_adb(adb_path, ["shell", "getprop", "ro.build.version.release"], timeout=4.0, serial=serial)
        if r_ver.returncode == 0:
            android_ver = r_ver.stdout.strip()
    except Exception:
        pass

    try:
        r_bat = run_adb(adb_path, ["shell", "dumpsys", "battery"], timeout=4.0, serial=serial)
        if r_bat.returncode == 0:
            m = re.search(r"^\s*level:\s*(\d+)", r_bat.stdout, re.MULTILINE)
            if m:
                battery_pct = int(m.group(1))
    except Exception:
        pass

    try:
        r_pkg = run_adb(adb_path, ["shell", "pm", "path", PACKAGE_NAME], timeout=4.0, serial=serial)
        installed = r_pkg.returncode == 0 and "package:" in r_pkg.stdout
    except Exception:
        pass

    if installed:
        try:
            daemon_active = check_daemon_alive(adb_path, serial)
        except Exception:
            daemon_active = False

    return {
        "android_version": android_ver,
        "battery_pct": battery_pct,
        "matrixos_installed": installed,
        "daemon_active": daemon_active,
    }


class PreflightManager:
    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._poll_lock = threading.Lock()
        self._os_info = get_os_info()
        self._apk_info = inspect_embedded_apk()

        existing = find_existing_adb()
        if existing:
            self.adb_status = "ready"
            self.adb_progress = 100
            self.adb_downloaded_mb = 0.0
            self.adb_total_mb = 0.0
            self.adb_message = "Conector USB listo"
            self.adb_path: Optional[str] = existing
            self.adb_error = ""
        else:
            self.adb_status = "missing"
            self.adb_progress = 0
            self.adb_downloaded_mb = 0.0
            self.adb_total_mb = 0.0
            self.adb_message = "Pendiente de descarga automática (~10 MB)"
            self.adb_path = None
            self.adb_error = ""

        self._driver_cache_ts = 0.0
        self._driver_cache: dict[str, Any] = {
            "status": "ok",
            "needs_driver": False,
            "label": "No requiere drivers extra" if self._os_info["system"] != "Windows" else "Verificando drivers...",
            "detail": "",
            "help_url": "",
            "guide_url": "",
        }

        self._deep_serial = ""
        self._deep_ts = 0.0
        self._deep_cache: dict[str, Any] = {
            "android_version": "",
            "battery_pct": None,
            "matrixos_installed": False,
            "daemon_active": False,
        }

    def invalidate_phone_cache(self) -> None:
        with self._lock:
            self._deep_ts = 0.0
            self._deep_serial = ""

    def start_adb_install(self) -> dict[str, Any]:
        with self._lock:
            existing = find_existing_adb()
            if existing:
                self.adb_status = "ready"
                self.adb_progress = 100
                self.adb_message = "Conector USB listo"
                self.adb_path = existing
                self.adb_error = ""
                return self._adb_dict_locked()
            if self.adb_status == "downloading":
                return self._adb_dict_locked()
            self.adb_status = "downloading"
            self.adb_progress = 0
            self.adb_downloaded_mb = 0.0
            self.adb_total_mb = 0.0
            self.adb_message = "Descargando herramientas USB oficiales..."
            self.adb_error = ""

        def worker() -> None:
            def progress_cb(done: int, total: int, msg: str) -> None:
                pct = int((done * 100) / total) if total > 0 else 0
                with self._lock:
                    self.adb_progress = max(0, min(100, pct))
                    self.adb_downloaded_mb = round(done / (1024.0 * 1024.0), 1)
                    self.adb_total_mb = round(total / (1024.0 * 1024.0), 1) if total > 0 else 0.0
                    self.adb_message = msg

            try:
                path = ensure_adb_available(progress_cb=progress_cb)
                with self._lock:
                    self.adb_path = path
                    self.adb_progress = 100
                    self.adb_message = "Conector USB listo"
                    self.adb_status = "ready"
                    self.adb_error = ""
            except Exception as exc:
                with self._lock:
                    self.adb_status = "error"
                    self.adb_error = str(exc)
                    self.adb_message = "No se pudo descargar el conector USB."

        threading.Thread(target=worker, daemon=True).start()
        with self._lock:
            return self._adb_dict_locked()

    def _adb_dict_locked(self) -> dict[str, Any]:
        return {
            "status": self.adb_status,
            "progress": self.adb_progress,
            "downloaded_mb": self.adb_downloaded_mb,
            "total_mb": self.adb_total_mb,
            "message": self.adb_message,
            "path": self.adb_path or "",
            "error": self.adb_error,
        }

    def _get_drivers(self, adb_ready: bool, device_connected: bool) -> dict[str, Any]:
        if self._os_info["system"] != "Windows":
            return {
                "status": "ok",
                "needs_driver": False,
                "label": "No requiere drivers extra",
                "detail": "",
                "help_url": "",
                "guide_url": "",
            }
        if device_connected:
            return {
                "status": "ok",
                "needs_driver": False,
                "label": "Conexión USB operativa",
                "detail": "",
                "help_url": "",
                "guide_url": "",
            }
        now = time.monotonic()
        with self._lock:
            if (now - self._driver_cache_ts) < 8.0:
                return dict(self._driver_cache)
        res = _windows_driver_probe() if adb_ready else {
            "status": "ok",
            "needs_driver": False,
            "label": "Se comprobará al conectar",
            "detail": "",
            "help_url": "",
            "guide_url": "",
        }
        with self._lock:
            self._driver_cache = res
            self._driver_cache_ts = now
            return dict(res)

    def get_phone_snapshot(self, include_deep: bool = True) -> dict[str, Any]:
        with self._lock:
            adb_path = self.adb_path if self.adb_status == "ready" else None

        if not adb_path:
            return {
                "state": "disconnected",
                "serial": "",
                "friendly_name": "",
                "model": "",
                "is_infinix_note_60_pro": False,
                "android_version": "",
                "battery_pct": None,
                "matrixos_installed": False,
                "daemon_active": False,
            }

        with self._poll_lock:
            dev: Optional[AdbDeviceInfo] = pick_primary_device(adb_path)

            if dev is None:
                with self._lock:
                    self._deep_serial = ""
                    self._deep_ts = 0.0
                return {
                    "state": "disconnected",
                    "serial": "",
                    "friendly_name": "",
                    "model": "",
                    "is_infinix_note_60_pro": False,
                    "android_version": "",
                    "battery_pct": None,
                    "matrixos_installed": False,
                    "daemon_active": False,
                }

            if dev.state == "unauthorized":
                return {
                    "state": "unauthorized",
                    "serial": dev.serial,
                    "friendly_name": "Teléfono esperando permiso",
                    "model": "",
                    "is_infinix_note_60_pro": False,
                    "android_version": "",
                    "battery_pct": None,
                    "matrixos_installed": False,
                    "daemon_active": False,
                }

            if dev.state != "device":
                return {
                    "state": "disconnected",
                    "serial": dev.serial,
                    "friendly_name": "",
                    "model": "",
                    "is_infinix_note_60_pro": False,
                    "android_version": "",
                    "battery_pct": None,
                    "matrixos_installed": False,
                    "daemon_active": False,
                }

            deep: dict[str, Any]
            now = time.monotonic()
            with self._lock:
                cache_valid = (
                    self._deep_serial == dev.serial
                    and (now - self._deep_ts) < 6.0
                )
                cached = dict(self._deep_cache)

            if include_deep and not cache_valid:
                deep = _probe_deep_phone_info(adb_path, dev.serial)
                with self._lock:
                    self._deep_serial = dev.serial
                    self._deep_ts = time.monotonic()
                    self._deep_cache = deep
            else:
                deep = cached

            return {
                "state": "connected",
                "serial": dev.serial,
                "friendly_name": dev.friendly_name,
                "model": dev.model,
                "is_infinix_note_60_pro": dev.is_infinix_note_60_pro,
                "android_version": deep.get("android_version", ""),
                "battery_pct": deep.get("battery_pct"),
                "matrixos_installed": bool(deep.get("matrixos_installed", False)),
                "daemon_active": bool(deep.get("daemon_active", False)),
            }

    def get_full_preflight(self) -> dict[str, Any]:
        with self._lock:
            adb_snap = self._adb_dict_locked()
            os_info = dict(self._os_info)
            apk_info = dict(self._apk_info)

        phone = self.get_phone_snapshot(include_deep=True)
        drivers = self._get_drivers(
            adb_ready=(adb_snap["status"] == "ready"),
            device_connected=(phone["state"] == "connected"),
        )
        return {
            "os": os_info,
            "adb": adb_snap,
            "drivers": drivers,
            "apk": apk_info,
            "phone": phone,
        }
