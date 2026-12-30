from __future__ import annotations

import atexit
import os
import shutil
import socket
import struct
import tempfile
import time
import zipfile
from pathlib import Path
from typing import Callable, Optional

from adb_manager import AdbDeviceInfo, list_devices, run_adb


PACKAGE_NAME = "com.matrixos.note60"
MAIN_ACTIVITY = "com.matrixos.note60/.MainActivity"
NOTIF_LISTENER = "com.matrixos.note60/com.matrixos.note60.service.MatrixNotificationListenerService"
DAEMON_CLASS = "com.matrixos.note60.hardware.MatrixAdbDaemon"
DAEMON_LOG = "/data/local/tmp/matrix_daemon.log"
DAEMON_PORT = 19288


def _is_physical_led(x: int, y: int) -> bool:
    if x < 0 or x >= 20 or y < 0 or y >= 15:
        return False
    if y in (0, 14):
        return 2 <= x <= 17
    if y in (1, 13):
        return 1 <= x <= 18
    return True


def _build_welcome_checkmark_frame() -> list[int]:
    """Construye un frame 290 ints ([3, 2, ...288 LEDs...]) con un check (✓) brillante."""
    grid = [[0] * 20 for _ in range(15)]
    check_pts = [
        (3, 8), (4, 9), (5, 10), (6, 11), (7, 12),
        (8, 11), (9, 10), (10, 9), (11, 8), (12, 7), (13, 6), (14, 5), (15, 4), (16, 3),
    ]
    for px, py in check_pts:
        for dy in (-1, 0):
            if _is_physical_led(px, py + dy):
                grid[py + dy][px] = 255
        if _is_physical_led(px + 1, py):
            grid[py][px + 1] = max(grid[py][px + 1], 180)

    # Marco suave en los bordes seguros
    for x in range(2, 18):
        grid[0][x] = max(grid[0][x], 50)
        grid[14][x] = max(grid[14][x], 50)

    leds288: list[int] = []
    for y in range(15):
        for x in range(20):
            if _is_physical_led(x, y):
                leds288.append(grid[y][x])
    assert len(leds288) == 288
    return [3, 2] + leds288


def _find_free_local_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


def _locate_archive_root() -> Optional[Path]:
    """Devuelve el archivo .pyz/.pyzw que contiene assets/MatrixOS.apk, o None si se ejecuta desempaquetado."""
    candidates: list[Path] = []
    here = Path(__file__).resolve()
    candidates.append(here)
    candidates.extend(here.parents)
    if os.environ.get("ARGV0"):
        candidates.append(Path(os.environ["ARGV0"]).resolve())

    for cand in candidates:
        if cand.is_file() and zipfile.is_zipfile(cand):
            return cand
    return None


class EmbeddedApkExtractor:
    def __init__(self) -> None:
        self._temp_dir: Optional[Path] = None
        atexit.register(self.cleanup)

    def extract_apk(self) -> Path:
        archive = _locate_archive_root()
        if archive is not None:
            tmp = Path(tempfile.mkdtemp(prefix="matrixos_apk_"))
            self._temp_dir = tmp
            out_apk = tmp / "MatrixOS.apk"
            with zipfile.ZipFile(archive, "r") as zf:
                with zf.open("assets/MatrixOS.apk") as src, open(out_apk, "wb") as dst:
                    shutil.copyfileobj(src, dst)
            return out_apk

        # Fallback si se ejecuta desde el árbol fuente sin empaquetar
        src_dir = Path(__file__).resolve().parent
        local_asset = src_dir / "assets" / "MatrixOS.apk"
        if local_asset.is_file():
            return local_asset
        gradle_apk = src_dir.parents[1] / "app/build/outputs/apk/debug/app-debug.apk"
        if gradle_apk.is_file():
            return gradle_apk
        raise FileNotFoundError("No se encontró el archivo MatrixOS.apk dentro del instalador.")

    def cleanup(self) -> None:
        if self._temp_dir and self._temp_dir.exists():
            shutil.rmtree(self._temp_dir, ignore_errors=True)
            self._temp_dir = None


def inspect_embedded_apk() -> dict[str, object]:
    """Verifica disponibilidad y tamaño de MatrixOS.apk sin extraerlo al disco."""
    archive = _locate_archive_root()
    if archive is not None:
        try:
            with zipfile.ZipFile(archive, "r") as zf:
                info = zf.getinfo("assets/MatrixOS.apk")
                size = int(info.file_size)
                return {
                    "ready": size > 0,
                    "size_bytes": size,
                    "size_mb": round(size / (1024.0 * 1024.0), 1),
                    "source": "embedded",
                }
        except KeyError:
            return {"ready": False, "size_bytes": 0, "size_mb": 0.0, "source": "missing"}

    src_dir = Path(__file__).resolve().parent
    for cand in (
        src_dir / "assets" / "MatrixOS.apk",
        src_dir.parents[1] / "app/build/outputs/apk/debug/app-debug.apk",
    ):
        if cand.is_file():
            size = int(cand.stat().st_size)
            return {
                "ready": size > 0,
                "size_bytes": size,
                "size_mb": round(size / (1024.0 * 1024.0), 1),
                "source": "local",
            }
    return {"ready": False, "size_bytes": 0, "size_mb": 0.0, "source": "missing"}


def check_daemon_alive(adb_path: str, serial: str) -> bool:
    """Verifica si MatrixAdbDaemon responde ping 0x04 por adb forward rápido."""
    local_port = _find_free_local_port()
    fwd = run_adb(adb_path, ["forward", f"tcp:{local_port}", f"tcp:{DAEMON_PORT}"], timeout=5.0, serial=serial)
    if fwd.returncode != 0:
        return False
    try:
        with socket.create_connection(("127.0.0.1", local_port), timeout=2.0) as sock:
            sock.settimeout(2.0)
            sock.sendall(bytes([0x04]))
            return sock.recv(1) == b"\x01"
    except OSError:
        return False
    finally:
        run_adb(adb_path, ["forward", "--remove", f"tcp:{local_port}"], timeout=5.0, serial=serial)


def pick_primary_device(adb_path: str) -> Optional[AdbDeviceInfo]:
    devs = list_devices(adb_path)
    for d in devs:
        if d.state == "device":
            return d
    return devs[0] if devs else None


def _parse_daemon_pids(ps_output: str) -> list[str]:
    pids: list[str] = []
    for line in ps_output.splitlines():
        if DAEMON_CLASS not in line:
            continue
        # Ignorar subshells wrapper si no son app_process, aunque matar por PID numérico es seguro
        parts = line.split()
        if len(parts) >= 2 and parts[1].isdigit():
            pids.append(parts[1])
    return pids


def _restart_daemon(adb_path: str, serial: str, log: Callable[[str], None]) -> None:
    ps_res = run_adb(adb_path, ["shell", "ps -ef"], timeout=10.0, serial=serial)
    old_pids = _parse_daemon_pids(ps_res.stdout)
    if old_pids:
        log(f"Deteniendo procesos anteriores del motor ({', '.join(old_pids)})...")
        run_adb(adb_path, ["shell", f"kill {' '.join(old_pids)}"], timeout=8.0, serial=serial)
        time.sleep(0.3)

    path_res = run_adb(adb_path, ["shell", f"pm path {PACKAGE_NAME}"], timeout=10.0, serial=serial)
    apk_path = ""
    for line in path_res.stdout.splitlines():
        line = line.strip()
        if line.startswith("package:"):
            apk_path = line[len("package:"):].strip()
            break
    if not apk_path:
        raise RuntimeError("MatrixOS no está instalado en el teléfono todavía.")

    log(f"Ruta del paquete en el teléfono: {apk_path}")
    launch_cmd = (
        f"nohup sh -c 'CLASSPATH=\"{apk_path}\" app_process / {DAEMON_CLASS}' "
        f"</dev/null >{DAEMON_LOG} 2>&1 &"
    )
    run_adb(adb_path, ["shell", launch_cmd], timeout=10.0, serial=serial)
    time.sleep(1.1)

    ps_after = run_adb(adb_path, ["shell", "ps -ef"], timeout=8.0, serial=serial)
    new_pids = _parse_daemon_pids(ps_after.stdout)
    log_res = run_adb(adb_path, ["shell", f"cat {DAEMON_LOG}"], timeout=8.0, serial=serial)
    log(f"Motor iniciado (PIDs={new_pids}): {log_res.stdout.strip()}")
    if not new_pids:
        raise RuntimeError("El motor de la pantalla trasera no respondió tras iniciarse.")


def _test_rear_leds(adb_path: str, serial: str, log: Callable[[str], None]) -> None:
    local_port = _find_free_local_port()
    fwd = run_adb(adb_path, ["forward", f"tcp:{local_port}", f"tcp:{DAEMON_PORT}"], timeout=8.0, serial=serial)
    if fwd.returncode != 0:
        raise RuntimeError(f"No se pudo abrir puente local de verificación: {fwd.stderr.strip()}")

    try:
        with socket.create_connection(("127.0.0.1", local_port), timeout=4.0) as sock:
            sock.settimeout(4.0)
            # 1) Ping (0x04 -> 1)
            sock.sendall(bytes([0x04]))
            ping_resp = sock.recv(1)
            log(f"Ping al controlador de 288 LEDs -> {list(ping_resp)}")
            if ping_resp != b"\x01":
                raise RuntimeError("El controlador físico de los LEDs traseros no respondió correctamente.")

            # 2) Patrón visual de bienvenida (✓) durante 2.5 s
            frame = _build_welcome_checkmark_frame()
            sock.sendall(bytes([0x01]) + struct.pack(">290i", *frame))
            frame_resp = sock.recv(1)
            log(f"Patrón de bienvenida en LEDs -> {list(frame_resp)}")
            if frame_resp != b"\x01":
                raise RuntimeError("No se pudo dibujar la prueba visual en los LEDs traseros.")

            time.sleep(2.5)

            # 3) Apagar matriz (0x03)
            sock.sendall(bytes([0x03]))
            off_resp = sock.recv(1)
            log(f"Apagado limpio tras prueba -> {list(off_resp)}")
    finally:
        run_adb(adb_path, ["forward", "--remove", f"tcp:{local_port}"], timeout=6.0, serial=serial)


def run_install_or_reactivate(
    adb_path: str,
    serial: str,
    reactivate_only: bool,
    step_cb: Callable[[int, str], None],
    log_cb: Callable[[str], None],
) -> None:
    """
    Ejecuta los 5 pasos del Paso 5:
    0: Instalando APK (saltado si reactivate_only)
    1: Configurando permisos automáticos
    2: Encendiendo el motor de la pantalla trasera
    3: Comprobando conexión con los 288 LEDs
    4: Abriendo MatrixOS en el teléfono
    """
    extractor = EmbeddedApkExtractor()
    try:
        # 1. Instalar APK
        if not reactivate_only:
            step_cb(0, "running")
            apk_file = extractor.extract_apk()
            log_cb(f"Instalando APK desde {apk_file}...")
            inst = run_adb(adb_path, ["install", "-r", str(apk_file)], timeout=90.0, serial=serial)
            log_cb(inst.stdout.strip() or inst.stderr.strip())
            if inst.returncode != 0 or "Failure" in (inst.stdout + inst.stderr):
                raise RuntimeError(
                    "No se pudo instalar la app. Si tu teléfono bloqueó la instalación por USB, "
                    "activa 'Instalar vía USB' en Opciones de desarrollador y vuelve a intentar."
                )
            step_cb(0, "done")
        else:
            step_cb(0, "done")
            log_cb("Modo reactivación rápida: omitiendo reinstalación del APK.")

        # 2. Permisos automáticos
        step_cb(1, "running")
        cmds = [
            ["shell", f"pm grant {PACKAGE_NAME} android.permission.POST_NOTIFICATIONS"],
            ["shell", f"pm grant {PACKAGE_NAME} android.permission.RECORD_AUDIO"],
            ["shell", f"cmd notification allow_listener {NOTIF_LISTENER}"],
            ["shell", f"dumpsys deviceidle whitelist +{PACKAGE_NAME}"],
        ]
        for args in cmds:
            r = run_adb(adb_path, args, timeout=10.0, serial=serial)
            msg = (r.stdout or r.stderr or "").strip()
            log_cb(f"adb {' '.join(args)} -> rc={r.returncode} {msg}")
        step_cb(1, "done")

        # 3. Encender motor trasero
        step_cb(2, "running")
        _restart_daemon(adb_path, serial, log_cb)
        step_cb(2, "done")

        # 4. Prueba visual 288 LEDs
        step_cb(3, "running")
        _test_rear_leds(adb_path, serial, log_cb)
        step_cb(3, "done")

        # 5. Abrir MatrixOS
        step_cb(4, "running")
        start_res = run_adb(adb_path, ["shell", f"am start -n {MAIN_ACTIVITY}"], timeout=10.0, serial=serial)
        log_cb(start_res.stdout.strip() or start_res.stderr.strip())
        step_cb(4, "done")
    finally:
        extractor.cleanup()


def run_uninstall(
    adb_path: str,
    serial: str,
    log_cb: Callable[[str], None],
) -> None:
    ps_res = run_adb(adb_path, ["shell", "ps -ef"], timeout=10.0, serial=serial)
    old_pids = _parse_daemon_pids(ps_res.stdout)
    if old_pids:
        log_cb(f"Deteniendo motor ({', '.join(old_pids)})...")
        run_adb(adb_path, ["shell", f"kill {' '.join(old_pids)}"], timeout=8.0, serial=serial)

    log_cb("Deteniendo aplicación y restaurando iluminación original de fábrica...")
    run_adb(adb_path, ["shell", f"am force-stop {PACKAGE_NAME}"], timeout=8.0, serial=serial)
    res_set = run_adb(adb_path, ["shell", "settings put global tran_led_lighting_setting 1"], timeout=8.0, serial=serial)
    log_cb(f"tran_led_lighting_setting=1 -> rc={res_set.returncode}")

    uninst = run_adb(adb_path, ["uninstall", PACKAGE_NAME], timeout=30.0, serial=serial)
    out = (uninst.stdout + "\n" + uninst.stderr).strip()
    log_cb(f"Desinstalación -> {out}")
    if uninst.returncode != 0 and "Unknown package" not in out:
        raise RuntimeError(f"No se pudo desinstalar MatrixOS: {out}")
