#!/usr/bin/env python3
from __future__ import annotations

import os
import shutil
import stat
import struct
import subprocess
import tempfile
import zipapp
import zipfile
import zlib
from pathlib import Path


ROOT_DIR = Path(__file__).resolve().parents[1]
INSTALLER_SRC = ROOT_DIR / "installer" / "src"
MACOS_HOST_SRC = ROOT_DIR / "installer" / "macos" / "MatrixHost.m"
APK_DEBUG = ROOT_DIR / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"
DIST_DIR = ROOT_DIR / "dist"


def find_java_home() -> str | None:
    candidates = [
        os.environ.get("JAVA_HOME", ""),
        "/Users/cast131/uhidroot-port/apk/buildtools_dl/jdk/Contents/Home",
    ]
    for c in candidates:
        if c and (Path(c) / "bin" / "java").exists():
            return c
    return None


def ensure_apk_up_to_date(skip_build_if_present: bool = False) -> Path:
    if skip_build_if_present and APK_DEBUG.is_file():
        print(f"Usando APK existente: {APK_DEBUG}")
        return APK_DEBUG

    gradlew = ROOT_DIR / "gradlew"
    if gradlew.is_file():
        env = os.environ.copy()
        jhome = find_java_home()
        if jhome:
            env["JAVA_HOME"] = jhome
        print("Verificando compilación de MatrixOS (./gradlew assembleDebug)...")
        res = subprocess.run([str(gradlew), "-p", str(ROOT_DIR), "assembleDebug"], env=env)
        if res.returncode != 0:
            raise SystemExit(f"Gradle falló con código {res.returncode}")

    if not APK_DEBUG.is_file():
        raise FileNotFoundError(f"No se encontró el APK en {APK_DEBUG}")
    return APK_DEBUG


def _png_chunk(chunk_type: bytes, data: bytes) -> bytes:
    crc = zlib.crc32(chunk_type + data) & 0xFFFFFFFF
    return struct.pack(">I", len(data)) + chunk_type + data + struct.pack(">I", crc)


def _render_matrix_icon_png(size: int) -> bytes:
    """Genera un PNG RGBA (size x size) estilo hardware monocromo con matriz de puntos."""
    glyph = [
        "10000000001",
        "11000000011",
        "10100000101",
        "10010001001",
        "10001010001",
        "10000100001",
        "10000000001",
        "10000000001",
        "10000000001",
        "00000000000",
        "01111111110",
    ]
    rows: list[bytes] = []
    corner_r = size * 0.21
    pad = size * 0.06
    half = size / 2.0

    grid_cols = 13
    grid_rows = 13
    margin = size * 0.16
    cell = (size - 2 * margin) / grid_cols

    for py in range(size):
        row = bytearray([0])
        for px in range(size):
            dx = max(abs(px + 0.5 - half) - (half - pad - corner_r), 0.0)
            dy = max(abs(py + 0.5 - half) - (half - pad - corner_r), 0.0)
            dist_corner = (dx * dx + dy * dy) ** 0.5
            if dist_corner > corner_r:
                row.extend((0, 0, 0, 0))
                continue

            r, g, b, a = 14, 14, 16, 255
            if dist_corner > corner_r - max(2.0, size * 0.014):
                r, g, b = 46, 46, 52

            gx = (px + 0.5 - margin) / cell
            gy = (py + 0.5 - margin) / cell
            ci = int(gx)
            ri = int(gy)
            if 0 <= ci < grid_cols and 0 <= ri < grid_rows:
                fx = gx - ci - 0.5
                fy = gy - ri - 0.5
                dot_dist = (fx * fx + fy * fy) ** 0.5
                if dot_dist <= 0.34:
                    lit = False
                    if 1 <= ci <= 11 and 1 <= ri <= 11:
                        lit = glyph[ri - 1][ci - 1] == "1"
                    if lit:
                        glow = max(0.0, 1.0 - dot_dist / 0.36)
                        val = int(205 + 45 * glow)
                        r, g, b = val, val, min(255, val + 3)
                    else:
                        r, g, b = 32, 32, 36

            row.extend((r, g, b, a))
        rows.append(bytes(row))

    raw = b"".join(rows)
    ihdr = struct.pack(">IIBBBBB", size, size, 8, 6, 0, 0, 0)
    idat = zlib.compress(raw, level=9)
    return (
        b"\x89PNG\r\n\x1a\n"
        + _png_chunk(b"IHDR", ihdr)
        + _png_chunk(b"IDAT", idat)
        + _png_chunk(b"IEND", b"")
    )


def _write_icns(dest_path: Path) -> None:
    chunks = []
    for ostype, px_size in ((b"ic07", 128), (b"ic08", 256), (b"ic09", 512)):
        png_bytes = _render_matrix_icon_png(px_size)
        chunks.append(ostype + struct.pack(">I", 8 + len(png_bytes)) + png_bytes)
    body = b"".join(chunks)
    header = b"icns" + struct.pack(">I", 8 + len(body))
    dest_path.write_bytes(header + body)


def _make_executable(path: Path) -> None:
    path.chmod(path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)


def _write_fallback_shell_launcher(exe_path: Path) -> None:
    script = """#!/bin/bash
set -u
export PATH="/opt/homebrew/bin:/usr/local/bin:/Library/Frameworks/Python.framework/Versions/Current/bin:/usr/bin:/bin:/usr/sbin:/sbin:${PATH:-}"
RESOURCES_DIR="$(cd "$(dirname "$0")/../Resources" && pwd)"
PYZ_FILE="$RESOURCES_DIR/MatrixOS_Instalador.pyz"
for cand in /opt/homebrew/bin/python3 /usr/local/bin/python3 /Library/Frameworks/Python.framework/Versions/Current/bin/python3 "$(command -v python3 2>/dev/null || true)" /usr/bin/python3; do
    [ -n "$cand" ] && [ -x "$cand" ] && "$cand" -V >/dev/null 2>&1 && exec "$cand" "$PYZ_FILE" >/tmp/matrixos_instalador.log 2>&1
done
osascript -e 'display dialog "Instala Python 3 para continuar." buttons {"Cerrar"}' >/dev/null 2>&1
exit 1
"""
    exe_path.write_text(script, encoding="utf-8")
    _make_executable(exe_path)


def _build_macos_app(pyz_path: Path) -> Path:
    app_dir = DIST_DIR / "MatrixOS Instalador.app"
    if app_dir.exists():
        shutil.rmtree(app_dir)

    contents_dir = app_dir / "Contents"
    macos_dir = contents_dir / "MacOS"
    res_dir = contents_dir / "Resources"
    macos_dir.mkdir(parents=True, exist_ok=True)
    res_dir.mkdir(parents=True, exist_ok=True)

    exe_name = "MatrixOSInstalador"
    exe_path = macos_dir / exe_name
    clang_bin = shutil.which("clang")

    if clang_bin and MACOS_HOST_SRC.is_file():
        print("Compilando host nativo macOS (Cocoa + WKWebView)...")
        compile_res = subprocess.run(
            [
                clang_bin,
                "-fobjc-arc",
                "-O2",
                "-Wall",
                "-Wextra",
                "-framework",
                "Cocoa",
                "-framework",
                "WebKit",
                str(MACOS_HOST_SRC),
                "-o",
                str(exe_path),
            ],
            capture_output=True,
            text=True,
        )
        if compile_res.stderr.strip():
            print(compile_res.stderr.strip())
        if compile_res.returncode != 0:
            raise SystemExit(f"clang falló al compilar MatrixHost.m (rc={compile_res.returncode})")
        _make_executable(exe_path)
    else:
        print("Aviso: clang no encontrado; usando lanzador shell de respaldo.")
        _write_fallback_shell_launcher(exe_path)

    info_plist = f"""<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleName</key>
    <string>MatrixOS Instalador</string>
    <key>CFBundleDisplayName</key>
    <string>MatrixOS Instalador</string>
    <key>CFBundleIdentifier</key>
    <string>com.matrixos.note60.installer</string>
    <key>CFBundleVersion</key>
    <string>2.0.0</string>
    <key>CFBundleShortVersionString</key>
    <string>2.0.0</string>
    <key>CFBundlePackageType</key>
    <string>APPL</string>
    <key>CFBundleExecutable</key>
    <string>{exe_name}</string>
    <key>CFBundleIconFile</key>
    <string>AppIcon</string>
    <key>LSMinimumSystemVersion</key>
    <string>11.0</string>
    <key>NSHighResolutionCapable</key>
    <true/>
    <key>NSAppTransportSecurity</key>
    <dict>
        <key>NSAllowsLocalNetworking</key>
        <true/>
    </dict>
</dict>
</plist>
"""
    (contents_dir / "Info.plist").write_text(info_plist, encoding="utf-8")

    res_pyz = res_dir / "MatrixOS_Instalador.pyz"
    shutil.copy2(pyz_path, res_pyz)
    _make_executable(res_pyz)

    _write_icns(res_dir / "AppIcon.icns")

    if shutil.which("codesign"):
        sign_res = subprocess.run(
            ["codesign", "--force", "--deep", "--sign", "-", str(app_dir)],
            capture_output=True,
            text=True,
        )
        if sign_res.returncode != 0:
            raise SystemExit(f"codesign falló: {sign_res.stderr.strip()}")
        print(f"Firmado ad-hoc: {app_dir}")

    return app_dir


def _build_windows_launcher() -> Path:
    bat_path = DIST_DIR / "Abrir_en_Windows.bat"
    lines = [
        "@echo off",
        "setlocal",
        'set "PYZ=%~dp0MatrixOS_Instalador.pyz"',
        'if not exist "%PYZ%" (',
        '  echo No se encontro MatrixOS_Instalador.pyz en esta carpeta.',
        "  pause",
        "  exit /b 1",
        ")",
        'where py >nul 2>&1 && py -3 -c "import sys; assert sys.version_info[0]>=3" >nul 2>&1 && (',
        '  start "" pyw -3 "%PYZ%" >nul 2>&1 || start "" py -3 "%PYZ%"',
        "  exit /b 0",
        ")",
        'where pythonw >nul 2>&1 && pythonw -c "import sys; assert sys.version_info[0]>=3" >nul 2>&1 && (',
        '  start "" pythonw "%PYZ%"',
        "  exit /b 0",
        ")",
        'where python >nul 2>&1 && python -c "import sys; assert sys.version_info[0]>=3" >nul 2>&1 && (',
        '  start "" python "%PYZ%"',
        "  exit /b 0",
        ")",
        'where python3 >nul 2>&1 && python3 -c "import sys; assert sys.version_info[0]>=3" >nul 2>&1 && (',
        '  start "" python3 "%PYZ%"',
        "  exit /b 0",
        ")",
        "echo.",
        "echo No se detecto Python 3 en este PC.",
        "where winget >nul 2>&1 && (",
        "  echo Intentando instalar Python 3 automaticamente con winget...",
        "  winget install -e --id Python.Python.3.12 --accept-source-agreements --accept-package-agreements",
        '  if not errorlevel 1 (',
        '    echo Python instalado. Reiniciando MatrixOS Instalador...',
        '    start "" py -3 "%PYZ%" >nul 2>&1 || start "" python "%PYZ%"',
        "    exit /b 0",
        "  )",
        ")",
        "echo Abriendo pagina oficial para instalar Python 3...",
        'start "" "https://www.python.org/downloads/windows/"',
        "pause",
        "exit /b 1",
    ]
    bat_path.write_bytes(("\r\n".join(lines) + "\r\n").encode("utf-8"))
    return bat_path


def _build_linux_launcher() -> Path:
    sh_path = DIST_DIR / "Abrir_en_Linux.sh"
    script = """#!/bin/bash
set -u
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PYZ_FILE="$SCRIPT_DIR/MatrixOS_Instalador.pyz"

if command -v python3 >/dev/null 2>&1 && python3 -V >/dev/null 2>&1; then
    exec python3 "$PYZ_FILE"
fi

MSG="Necesitas Python 3 para abrir MatrixOS Instalador (por ejemplo: sudo apt install python3)."
if command -v zenity >/dev/null 2>&1; then
    zenity --error --title="MatrixOS Instalador" --text="$MSG"
elif command -v kdialog >/dev/null 2>&1; then
    kdialog --error "$MSG"
else
    echo "$MSG"
fi
exit 1
"""
    sh_path.write_text(script, encoding="utf-8")
    _make_executable(sh_path)
    return sh_path


def _build_universal_zip(items: list[Path]) -> Path:
    zip_path = DIST_DIR / "MatrixOS_Instalador_Universal.zip"
    with zipfile.ZipFile(zip_path, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for item in items:
            if item.is_dir():
                for sub in sorted(item.rglob("*")):
                    if sub.is_dir():
                        continue
                    rel = sub.relative_to(DIST_DIR).as_posix()
                    st = sub.stat()
                    zi = zipfile.ZipInfo(rel)
                    zi.external_attr = (st.st_mode & 0xFFFF) << 16
                    zi.compress_type = zipfile.ZIP_DEFLATED
                    zf.writestr(zi, sub.read_bytes())
            elif item.is_file():
                rel = item.name
                st = item.stat()
                zi = zipfile.ZipInfo(rel)
                zi.external_attr = (st.st_mode & 0xFFFF) << 16
                zi.compress_type = zipfile.ZIP_DEFLATED
                zf.writestr(zi, item.read_bytes())
    return zip_path


def build_archives() -> None:
    apk_path = ensure_apk_up_to_date(skip_build_if_present=False)
    DIST_DIR.mkdir(parents=True, exist_ok=True)

    # Limpiar nombres obsoletos de versiones previas
    for stale in (
        "MatrixOS_Instalador.pyzw",
        "MatrixOS_Instalador_Windows.bat",
        "MatrixOS_Instalador_Linux.sh",
    ):
        stale_path = DIST_DIR / stale
        if stale_path.exists():
            stale_path.unlink()

    pyz_path = DIST_DIR / "MatrixOS_Instalador.pyz"
    readme_path = DIST_DIR / "LEEME.txt"

    with tempfile.TemporaryDirectory(prefix="matrixos_zipapp_") as stage:
        stage_dir = Path(stage) / "payload"
        shutil.copytree(
            INSTALLER_SRC,
            stage_dir,
            ignore=shutil.ignore_patterns("__pycache__", "*.pyc", "*.pyo", "gui_app.py"),
        )
        assets_dir = stage_dir / "assets"
        assets_dir.mkdir(parents=True, exist_ok=True)
        shutil.copy2(apk_path, assets_dir / "MatrixOS.apk")

        zipapp.create_archive(
            source=stage_dir,
            target=pyz_path,
            interpreter="/usr/bin/env python3",
            compressed=True,
        )

    _make_executable(pyz_path)
    app_path = _build_macos_app(pyz_path)
    win_path = _build_windows_launcher()
    lin_path = _build_linux_launcher()

    readme_text = "\n".join([
        "MatrixOS Instalador — Infinix NOTE 60 Pro",
        "=========================================",
        "• macOS: doble clic en 'MatrixOS Instalador.app'.",
        "• Windows: doble clic en 'Abrir_en_Windows.bat'.",
        "• Linux: ejecuta './Abrir_en_Linux.sh' (o python3 MatrixOS_Instalador.pyz).",
        "Conecta tu Infinix NOTE 60 Pro por cable USB de datos y sigue los 5 pasos.",
    ]) + "\n"
    readme_path.write_text(readme_text, encoding="utf-8")

    univ_zip = _build_universal_zip([pyz_path, app_path, win_path, lin_path, readme_path])

    print(f"Generado: {pyz_path} ({pyz_path.stat().st_size:,} bytes)")
    print(f"Generado: {app_path}")
    print(f"Generado: {win_path} ({win_path.stat().st_size:,} bytes)")
    print(f"Generado: {lin_path} ({lin_path.stat().st_size:,} bytes)")
    print(f"Generado: {readme_path} ({readme_path.stat().st_size:,} bytes)")
    print(f"Generado: {univ_zip} ({univ_zip.stat().st_size:,} bytes)")


if __name__ == "__main__":
    build_archives()
