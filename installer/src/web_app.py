from __future__ import annotations

import atexit
import json
import os
import platform
import secrets
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import urllib.parse
import webbrowser
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Optional

from preflight import PreflightManager
from matrix_workflow import run_install_or_reactivate, run_uninstall


INSTALL_STEP_TITLES = [
    "Instalando MatrixOS en el teléfono",
    "Configurando permisos automáticos",
    "Encendiendo el motor de la pantalla trasera",
    "Comprobando conexión con los 288 LEDs",
    "Abriendo MatrixOS en el teléfono",
]

UNINSTALL_STEP_TITLES = [
    "Deteniendo servicio y restaurando iluminación de fábrica",
    "Desinstalando MatrixOS del teléfono",
]


class InstallerState:
    def __init__(self, token: str) -> None:
        self.token = token
        self.lock = threading.Lock()
        self.preflight = PreflightManager()
        self.last_heartbeat = time.monotonic()
        self.seen_heartbeat = False
        self.shutdown_requested = False

        self.job_running = False
        self.job_mode = "install"
        self.job_status = "idle"  # idle | running | success | error
        self.job_error = ""
        self.job_steps: list[dict[str, str]] = []
        self.job_logs: list[str] = []

    def touch_heartbeat(self) -> None:
        with self.lock:
            self.seen_heartbeat = True
            self.last_heartbeat = time.monotonic()

    def start_job(self, mode: str, serial: str) -> tuple[bool, str]:
        with self.lock:
            if self.job_running:
                return False, "Ya hay una operación en curso."
            if self.preflight.adb_status != "ready" or not self.preflight.adb_path:
                return False, "El conector USB aún no está listo."
            adb_path = self.preflight.adb_path
            self.job_running = True
            self.job_mode = mode
            self.job_status = "running"
            self.job_error = ""
            self.job_logs = []
            titles = UNINSTALL_STEP_TITLES if mode == "uninstall" else INSTALL_STEP_TITLES
            self.job_steps = [{"title": t, "state": "pending"} for t in titles]

        def log_cb(line: str) -> None:
            with self.lock:
                self.job_logs.append(line)

        def step_cb(idx: int, st: str) -> None:
            with self.lock:
                if 0 <= idx < len(self.job_steps):
                    self.job_steps[idx]["state"] = st

        def worker() -> None:
            try:
                if mode == "uninstall":
                    step_cb(0, "running")
                    run_uninstall(adb_path, serial, log_cb)
                    step_cb(0, "done")
                    step_cb(1, "done")
                else:
                    run_install_or_reactivate(
                        adb_path=adb_path,
                        serial=serial,
                        reactivate_only=(mode == "reactivate"),
                        step_cb=step_cb,
                        log_cb=log_cb,
                    )
                with self.lock:
                    self.job_status = "success"
            except Exception as exc:
                with self.lock:
                    self.job_status = "error"
                    self.job_error = str(exc)
                    for step in self.job_steps:
                        if step["state"] == "running":
                            step["state"] = "error"
                    self.job_logs.append(f"ERROR: {exc}")
            finally:
                self.preflight.invalidate_phone_cache()
                with self.lock:
                    self.job_running = False
                    self.last_heartbeat = time.monotonic()

        threading.Thread(target=worker, daemon=True).start()
        return True, "ok"

    def get_job_snapshot(self) -> dict[str, Any]:
        with self.lock:
            return {
                "running": self.job_running,
                "mode": self.job_mode,
                "status": self.job_status,
                "error": self.job_error,
                "steps": [dict(s) for s in self.job_steps],
                "logs": list(self.job_logs),
            }


def _find_chromium_app_binary() -> Optional[str]:
    sys_name = platform.system()
    if sys_name == "Windows":
        pf = os.environ.get("ProgramFiles", r"C:\Program Files")
        pf86 = os.environ.get("ProgramFiles(x86)", r"C:\Program Files (x86)")
        local = os.environ.get("LOCALAPPDATA", "")
        candidates = [
            shutil.which("msedge.exe") or "",
            str(Path(pf86) / "Microsoft/Edge/Application/msedge.exe"),
            str(Path(pf) / "Microsoft/Edge/Application/msedge.exe"),
            shutil.which("chrome.exe") or "",
            str(Path(pf) / "Google/Chrome/Application/chrome.exe"),
            str(Path(pf86) / "Google/Chrome/Application/chrome.exe"),
            str(Path(local) / "Google/Chrome/Application/chrome.exe") if local else "",
            shutil.which("brave.exe") or "",
            str(Path(pf) / "BraveSoftware/Brave-Browser/Application/brave.exe"),
        ]
        for c in candidates:
            if c and Path(c).is_file():
                return c
        return None

    if sys_name == "Linux":
        for name in ("chromium", "chromium-browser", "google-chrome", "brave-browser", "microsoft-edge"):
            found = shutil.which(name)
            if found and Path(found).is_file():
                return found
        return None

    return None


def _open_dedicated_window_or_browser(url: str) -> None:
    app_bin = _find_chromium_app_binary()
    if app_bin:
        try:
            profile_dir = Path(tempfile.mkdtemp(prefix="matrixos_win_"))
            atexit.register(lambda d=profile_dir: shutil.rmtree(d, ignore_errors=True))
            kwargs: dict[str, Any] = {}
            if platform.system() == "Windows":
                kwargs["creationflags"] = getattr(subprocess, "CREATE_NO_WINDOW", 0x08000000)
            subprocess.Popen(
                [
                    app_bin,
                    f"--app={url}",
                    "--window-size=940,640",
                    f"--user-data-dir={profile_dir}",
                    "--no-first-run",
                    "--no-default-browser-check",
                ],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                **kwargs,
            )
            return
        except Exception:
            pass
    webbrowser.open(url, new=1)


def _open_external_url(url: str) -> bool:
    url = url.strip()
    if not (url.startswith("https://") or url.startswith("http://") or url.startswith("ms-settings:")):
        return False
    try:
        if platform.system() == "Windows" and hasattr(os, "startfile"):
            os.startfile(url)  # type: ignore[attr-defined]
            return True
        return bool(webbrowser.open(url, new=2))
    except Exception:
        return False


HTML_PAGE = """<!DOCTYPE html>
<html lang="es">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1" />
<title>MatrixOS Instalador</title>
<style>
  :root {
    --sidebar: #141416;
    --bg: #0d0d0f;
    --panel: #18181b;
    --panel-2: #1f1f23;
    --border: #27272a;
    --text: #f4f4f5;
    --muted: #a1a1aa;
    --dim: #71717a;
    --btn-bg: #f4f4f5;
    --btn-fg: #09090b;
    --btn-sec: #27272a;
    --ok: #22c55e;
    --warn: #f59e0b;
    --err: #ef4444;
  }
  * { box-sizing: border-box; }
  html, body {
    margin: 0;
    padding: 0;
    width: 100vw;
    height: 100vh;
    overflow: hidden;
    background: var(--bg);
    color: var(--text);
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
    font-size: 14px;
    -webkit-font-smoothing: antialiased;
    user-select: none;
  }
  .app-shell {
    display: flex;
    width: 100%;
    height: 100%;
  }

  /* SIDEBAR */
  .sidebar {
    width: 245px;
    flex-shrink: 0;
    background: var(--sidebar);
    border-right: 1px solid var(--border);
    display: flex;
    flex-direction: column;
    padding: 20px 14px 14px;
  }
  .brand {
    display: flex;
    align-items: center;
    gap: 11px;
    padding: 0 8px 18px;
    border-bottom: 1px solid var(--border);
    margin-bottom: 16px;
  }
  .brand-title {
    font-size: 15px;
    font-weight: 600;
    letter-spacing: -0.01em;
    color: var(--text);
  }
  .brand-sub {
    font-size: 11.5px;
    color: var(--dim);
    margin-top: 2px;
  }
  .nav-steps {
    display: flex;
    flex-direction: column;
    gap: 4px;
    flex: 1;
  }
  .nav-step {
    display: flex;
    align-items: center;
    gap: 10px;
    padding: 9px 10px;
    border-radius: 8px;
    border: 1px solid transparent;
    background: transparent;
    color: var(--muted);
    font-family: inherit;
    font-size: 13px;
    font-weight: 500;
    text-align: left;
    cursor: pointer;
    transition: background 0.12s ease, color 0.12s ease;
  }
  .nav-step:hover {
    background: rgba(255, 255, 255, 0.04);
    color: var(--text);
  }
  .nav-step.active {
    background: var(--panel-2);
    border-color: var(--border);
    color: var(--text);
    font-weight: 600;
  }
  .nav-num {
    width: 20px;
    height: 20px;
    border-radius: 6px;
    background: #222226;
    color: var(--dim);
    display: grid;
    place-items: center;
    font-size: 11px;
    font-weight: 600;
    flex-shrink: 0;
  }
  .nav-step.active .nav-num {
    background: var(--btn-bg);
    color: var(--btn-fg);
  }
  .nav-step.done .nav-num {
    background: rgba(34, 197, 94, 0.15);
    color: var(--ok);
  }

  .usb-pill-box {
    background: var(--panel);
    border: 1px solid var(--border);
    border-radius: 10px;
    padding: 11px 12px;
    margin-bottom: 10px;
  }
  .usb-pill-head {
    display: flex;
    align-items: center;
    gap: 8px;
    font-size: 12.5px;
    font-weight: 600;
  }
  .usb-pill-sub {
    margin-top: 4px;
    font-size: 11.5px;
    color: var(--dim);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .dot {
    width: 8px;
    height: 8px;
    border-radius: 999px;
    display: inline-block;
    flex-shrink: 0;
  }
  .dot-ok { background: var(--ok); }
  .dot-warn { background: var(--warn); }
  .dot-err { background: var(--err); }
  .dot-muted { background: #52525b; }

  .sidebar-footer-btn {
    background: transparent;
    border: none;
    color: var(--dim);
    font-family: inherit;
    font-size: 12px;
    text-align: left;
    padding: 6px 8px;
    cursor: pointer;
    border-radius: 6px;
  }
  .sidebar-footer-btn:hover {
    color: #fca5a5;
    background: rgba(239, 68, 68, 0.08);
  }

  /* RIGHT COLUMN */
  .main-col {
    flex: 1;
    display: flex;
    flex-direction: column;
    min-width: 0;
    height: 100%;
  }
  .workspace {
    flex: 1;
    overflow-y: auto;
    padding: 26px 32px 20px;
  }
  .bottom-bar {
    height: 56px;
    flex-shrink: 0;
    border-top: 1px solid var(--border);
    background: var(--sidebar);
    padding: 0 32px;
    display: flex;
    align-items: center;
    justify-content: space-between;
  }

  h1 {
    margin: 0 0 6px;
    font-size: 20px;
    font-weight: 600;
    letter-spacing: -0.02em;
  }
  .subtitle {
    margin: 0 0 20px;
    color: var(--muted);
    font-size: 13.5px;
    line-height: 1.45;
  }

  .card {
    background: var(--panel);
    border: 1px solid var(--border);
    border-radius: 12px;
    padding: 16px 18px;
  }
  .section-title {
    font-size: 12px;
    font-weight: 600;
    text-transform: uppercase;
    letter-spacing: 0.06em;
    color: var(--dim);
    margin: 0 0 10px;
  }

  /* DIAGNOSTIC TABLE */
  .diag-table {
    display: flex;
    flex-direction: column;
    border: 1px solid var(--border);
    border-radius: 12px;
    background: var(--panel);
    overflow: hidden;
    margin-bottom: 16px;
  }
  .diag-row {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    padding: 11px 16px;
    border-bottom: 1px solid var(--border);
  }
  .diag-row:last-child { border-bottom: none; }
  .diag-left {
    display: flex;
    align-items: center;
    gap: 10px;
    min-width: 0;
  }
  .diag-key {
    font-weight: 500;
    color: var(--text);
    white-space: nowrap;
  }
  .diag-val {
    font-size: 13px;
    color: var(--muted);
    text-align: right;
    display: flex;
    align-items: center;
    gap: 10px;
  }

  .smart-banner {
    background: var(--panel-2);
    border: 1px solid #3f3f46;
    border-radius: 12px;
    padding: 14px 16px;
    margin-bottom: 16px;
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 14px;
  }
  .smart-banner strong { font-size: 13.5px; display: block; margin-bottom: 2px; }
  .smart-banner span { font-size: 12.5px; color: var(--muted); }

  .action-grid {
    display: grid;
    grid-template-columns: 1fr 1fr;
    gap: 12px;
  }
  .action-card {
    background: var(--panel);
    border: 1px solid var(--border);
    border-radius: 12px;
    padding: 16px;
    text-align: left;
    cursor: pointer;
    color: var(--text);
    font-family: inherit;
    transition: border-color 0.15s ease, background 0.15s ease;
  }
  .action-card:hover {
    border-color: #52525b;
    background: var(--panel-2);
  }
  .action-card.recommended {
    border-color: #71717a;
    background: #1b1b20;
  }
  .action-card h3 {
    margin: 0 0 6px;
    font-size: 14.5px;
    font-weight: 600;
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
  }
  .action-card p {
    margin: 0;
    font-size: 12.5px;
    color: var(--muted);
    line-height: 1.45;
  }
  .badge {
    font-size: 11px;
    font-weight: 600;
    padding: 2px 8px;
    border-radius: 999px;
    background: rgba(34, 197, 94, 0.14);
    color: var(--ok);
  }

  /* TWO-COLUMN INSTRUCTIONS */
  .two-col {
    display: grid;
    grid-template-columns: 1.15fr 0.85fr;
    gap: 20px;
    align-items: start;
  }
  .inst-list {
    display: flex;
    flex-direction: column;
    gap: 12px;
  }
  .inst-item {
    display: flex;
    gap: 12px;
    align-items: flex-start;
    background: var(--panel);
    border: 1px solid var(--border);
    border-radius: 10px;
    padding: 12px 14px;
    line-height: 1.45;
    font-size: 13.5px;
  }
  .inst-num {
    width: 22px;
    height: 22px;
    border-radius: 6px;
    background: var(--panel-2);
    border: 1px solid var(--border);
    color: var(--text);
    font-size: 12px;
    font-weight: 600;
    display: grid;
    place-items: center;
    flex-shrink: 0;
  }
  .mockup-box {
    background: var(--panel);
    border: 1px solid var(--border);
    border-radius: 12px;
    padding: 14px;
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 8px;
  }
  .mockup-caption {
    font-size: 11.5px;
    color: var(--dim);
    text-align: center;
  }

  /* BUTTONS */
  .btn {
    font-family: inherit;
    font-size: 13px;
    font-weight: 600;
    border-radius: 8px;
    padding: 8px 16px;
    cursor: pointer;
    border: 1px solid transparent;
    transition: opacity 0.12s ease, background 0.12s ease;
  }
  .btn:disabled { opacity: 0.4; cursor: not-allowed; }
  .btn-primary {
    background: var(--btn-bg);
    color: var(--btn-fg);
  }
  .btn-primary:hover:not(:disabled) { background: #ffffff; }
  .btn-secondary {
    background: var(--btn-sec);
    color: var(--text);
    border-color: #3f3f46;
  }
  .btn-secondary:hover:not(:disabled) { background: #323238; }
  .btn-sm {
    padding: 5px 11px;
    font-size: 12px;
    border-radius: 6px;
  }

  /* STEP 4 DIAGRAM & SPEC */
  .cable-diagram {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 14px;
    background: var(--panel);
    border: 1px solid var(--border);
    border-radius: 12px;
    padding: 18px 22px;
    margin-bottom: 16px;
  }
  .node-box {
    display: flex;
    align-items: center;
    gap: 10px;
    min-width: 170px;
  }
  .node-icon {
    width: 38px;
    height: 38px;
    border-radius: 9px;
    background: var(--panel-2);
    border: 1px solid var(--border);
    display: grid;
    place-items: center;
    font-size: 16px;
  }
  .wire-track {
    flex: 1;
    display: flex;
    align-items: center;
    gap: 8px;
  }
  .wire-line {
    flex: 1;
    height: 2px;
    background: #3f3f46;
    transition: background 0.25s ease;
  }
  .wire-line.ok { background: var(--ok); }
  .wire-line.warn { background: var(--warn); }
  .wire-badge {
    font-size: 11.5px;
    font-weight: 600;
    padding: 3px 10px;
    border-radius: 999px;
    border: 1px solid var(--border);
    background: var(--panel-2);
    color: var(--muted);
    white-space: nowrap;
  }
  .spec-grid {
    display: grid;
    grid-template-columns: repeat(2, 1fr);
    gap: 10px;
  }
  .spec-item {
    background: var(--panel-2);
    border: 1px solid var(--border);
    border-radius: 9px;
    padding: 10px 12px;
  }
  .spec-k { font-size: 11.5px; color: var(--dim); margin-bottom: 3px; }
  .spec-v { font-size: 13.5px; font-weight: 600; }

  .alert-box {
    border-radius: 10px;
    padding: 14px 16px;
    border: 1px solid var(--border);
    background: var(--panel);
    margin-bottom: 14px;
    display: flex;
    align-items: flex-start;
    justify-content: space-between;
    gap: 12px;
  }
  .alert-warn { border-color: rgba(245, 158, 11, 0.45); }
  .alert-err { border-color: rgba(239, 68, 68, 0.5); }

  details {
    background: var(--panel);
    border: 1px solid var(--border);
    border-radius: 10px;
    padding: 10px 14px;
    margin-top: 12px;
  }
  summary {
    cursor: pointer;
    font-size: 13px;
    font-weight: 600;
    color: var(--text);
  }
  .help-ul {
    margin: 10px 0 2px;
    padding-left: 18px;
    color: var(--muted);
    font-size: 12.5px;
    line-height: 1.55;
  }

  /* STEP 5 PROGRESS + 20x15 LED PREVIEW */
  .lin-prog-track {
    height: 6px;
    border-radius: 999px;
    background: var(--panel-2);
    overflow: hidden;
    margin-bottom: 16px;
  }
  .lin-prog-fill {
    height: 100%;
    width: 0%;
    background: var(--text);
    transition: width 0.3s ease;
  }
  .step5-grid {
    display: grid;
    grid-template-columns: 1fr 220px;
    gap: 18px;
    align-items: start;
  }
  .task-list {
    display: flex;
    flex-direction: column;
    gap: 8px;
  }
  .task-row {
    display: flex;
    align-items: center;
    gap: 11px;
    background: var(--panel);
    border: 1px solid var(--border);
    border-radius: 9px;
    padding: 10px 13px;
    font-size: 13px;
  }
  .task-icon {
    width: 18px;
    height: 18px;
    display: grid;
    place-items: center;
    font-weight: 700;
    font-size: 12px;
    flex-shrink: 0;
  }
  .spin {
    width: 14px;
    height: 14px;
    border: 2px solid #3f3f46;
    border-top-color: var(--text);
    border-radius: 999px;
    animation: spin 0.75s linear infinite;
  }
  @keyframes spin { to { transform: rotate(360deg); } }
  @keyframes pulseRing { 0%, 100% { opacity: 1; } 50% { opacity: 0.35; } }
  .pulse-svg { animation: pulseRing 1.3s ease-in-out infinite; }

  .matrix-preview-card {
    background: var(--panel);
    border: 1px solid var(--border);
    border-radius: 12px;
    padding: 14px;
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 10px;
  }
  .led-grid {
    display: grid;
    grid-template-columns: repeat(20, 7px);
    grid-template-rows: repeat(15, 7px);
    gap: 2px;
    padding: 8px;
    background: #070709;
    border-radius: 8px;
    border: 1px solid #27272a;
  }
  .led-cell {
    width: 7px;
    height: 7px;
    border-radius: 2px;
    background: #141418;
    transition: background 0.2s ease, box-shadow 0.2s ease;
  }
  .led-cell.cut { visibility: hidden; }
  .led-cell.on {
    background: #f4f4f5;
    box-shadow: 0 0 4px rgba(244, 244, 245, 0.75);
  }
  .led-cell.dim {
    background: #52525b;
  }

  pre.logs {
    user-select: text;
    margin: 10px 0 0;
    background: #09090b;
    border: 1px solid var(--border);
    border-radius: 8px;
    padding: 10px 12px;
    font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
    font-size: 11.5px;
    line-height: 1.45;
    color: var(--muted);
    max-height: 140px;
    overflow: auto;
    white-space: pre-wrap;
    word-break: break-word;
  }

  .modal-backdrop {
    position: fixed;
    inset: 0;
    background: rgba(0, 0, 0, 0.65);
    display: grid;
    place-items: center;
    z-index: 50;
  }
  .modal-box {
    width: 410px;
    background: var(--panel);
    border: 1px solid #3f3f46;
    border-radius: 14px;
    padding: 20px;
    box-shadow: 0 20px 50px rgba(0, 0, 0, 0.65);
  }
  .modal-box h3 { margin: 0 0 8px; font-size: 16px; }
  .modal-box p { margin: 0 0 18px; color: var(--muted); font-size: 13px; line-height: 1.5; }
  .modal-actions { display: flex; justify-content: flex-end; gap: 10px; }

  .hidden { display: none !important; }
</style>
</head>
<body>
<div class="app-shell" id="app-shell">
  <!-- SIDEBAR -->
  <aside class="sidebar">
    <div class="brand">
      <svg width="28" height="22" viewBox="0 0 28 22" fill="none" aria-hidden="true">
        <rect x="0.5" y="0.5" width="27" height="21" rx="5" fill="#18181b" stroke="#3f3f46"/>
        <circle cx="6" cy="6" r="1.4" fill="#f4f4f5"/>
        <circle cx="10" cy="6" r="1.4" fill="#52525b"/>
        <circle cx="14" cy="6" r="1.4" fill="#52525b"/>
        <circle cx="18" cy="6" r="1.4" fill="#52525b"/>
        <circle cx="22" cy="6" r="1.4" fill="#f4f4f5"/>
        <circle cx="6" cy="10" r="1.4" fill="#f4f4f5"/>
        <circle cx="10" cy="10" r="1.4" fill="#f4f4f5"/>
        <circle cx="14" cy="10" r="1.4" fill="#52525b"/>
        <circle cx="18" cy="10" r="1.4" fill="#f4f4f5"/>
        <circle cx="22" cy="10" r="1.4" fill="#f4f4f5"/>
        <circle cx="6" cy="14" r="1.4" fill="#f4f4f5"/>
        <circle cx="10" cy="14" r="1.4" fill="#52525b"/>
        <circle cx="14" cy="14" r="1.4" fill="#f4f4f5"/>
        <circle cx="18" cy="14" r="1.4" fill="#52525b"/>
        <circle cx="22" cy="14" r="1.4" fill="#f4f4f5"/>
        <circle cx="6" cy="18" r="1.4" fill="#f4f4f5"/>
        <circle cx="14" cy="18" r="1.4" fill="#52525b"/>
        <circle cx="22" cy="18" r="1.4" fill="#f4f4f5"/>
      </svg>
      <div>
        <div class="brand-title">MatrixOS</div>
        <div class="brand-sub">Infinix NOTE 60 Pro</div>
      </div>
    </div>

    <nav class="nav-steps" id="nav-steps">
      <button class="nav-step active" data-step="1"><span class="nav-num">1</span><span>Inicio y diagnóstico</span></button>
      <button class="nav-step" data-step="2"><span class="nav-num">2</span><span>Activar desarrollador</span></button>
      <button class="nav-step" data-step="3"><span class="nav-num">3</span><span>Depuración USB</span></button>
      <button class="nav-step" data-step="4"><span class="nav-num">4</span><span>Conectar teléfono</span></button>
      <button class="nav-step" data-step="5"><span class="nav-num">5</span><span>Instalar y activar</span></button>
    </nav>

    <div class="usb-pill-box">
      <div class="usb-pill-head">
        <span class="dot dot-muted" id="side-usb-dot"></span>
        <span id="side-usb-title">Sin teléfono</span>
      </div>
      <div class="usb-pill-sub" id="side-usb-sub">Conecta tu Infinix por cable USB</div>
    </div>

    <button class="sidebar-footer-btn" id="btn-sidebar-uninstall">Desinstalar / Restaurar fábrica</button>
  </aside>

  <!-- MAIN AREA -->
  <div class="main-col">
    <main class="workspace">
      <!-- STEP 1 -->
      <section id="step-1">
        <h1>Inicio y diagnóstico</h1>
        <p class="subtitle">Comprobación automática del equipo, herramientas USB y teléfono conectado.</p>

        <div class="section-title">Estado del sistema</div>
        <div class="diag-table">
          <div class="diag-row">
            <div class="diag-left"><span class="dot dot-ok"></span><span class="diag-key">Sistema operativo</span></div>
            <div class="diag-val" id="diag-os">Comprobando...</div>
          </div>
          <div class="diag-row">
            <div class="diag-left"><span class="dot dot-muted" id="diag-adb-dot"></span><span class="diag-key">Conector USB</span></div>
            <div class="diag-val">
              <span id="diag-adb-text">Comprobando...</span>
              <button class="btn btn-secondary btn-sm hidden" id="btn-prep-adb">Preparar ahora</button>
            </div>
          </div>
          <div class="diag-row">
            <div class="diag-left"><span class="dot dot-muted" id="diag-drv-dot"></span><span class="diag-key">Drivers USB</span></div>
            <div class="diag-val">
              <span id="diag-drv-text">Comprobando...</span>
              <button class="btn btn-secondary btn-sm hidden" id="btn-win-drv">Abrir Windows Update</button>
            </div>
          </div>
          <div class="diag-row">
            <div class="diag-left"><span class="dot dot-muted" id="diag-apk-dot"></span><span class="diag-key">Paquete MatrixOS.apk</span></div>
            <div class="diag-val" id="diag-apk-text">Comprobando...</div>
          </div>
          <div class="diag-row">
            <div class="diag-left"><span class="dot dot-muted" id="diag-phone-dot"></span><span class="diag-key">Teléfono conectado</span></div>
            <div class="diag-val" id="diag-phone-text">Esperando conexión...</div>
          </div>
        </div>

        <div class="smart-banner hidden" id="smart-banner">
          <div>
            <strong id="smart-title">Infinix NOTE 60 Pro detectado con MatrixOS instalado</strong>
            <span id="smart-desc">Puedes reactivar el motor trasero de inmediato o actualizar la aplicación.</span>
          </div>
          <div style="display:flex;gap:8px;flex-shrink:0;">
            <button class="btn btn-secondary btn-sm" id="btn-smart-update">Actualizar app</button>
            <button class="btn btn-primary btn-sm" id="btn-smart-reactivate">Reactivar motor ahora</button>
          </div>
        </div>

        <div class="section-title">Elige qué hacer</div>
        <div class="action-grid">
          <button class="action-card" id="card-install">
            <h3><span>Instalación guiada completa</span></h3>
            <p>Guía paso a paso para activar el permiso USB, instalar MatrixOS y probar los 288 LEDs traseros.</p>
          </button>
          <button class="action-card" id="card-reactivate">
            <h3><span>Solo reactivar tras reiniciar</span><span class="badge hidden" id="badge-rec">Recomendado</span></h3>
            <p>Si ya tienes MatrixOS instalado y reiniciaste tu Infinix, enciende de nuevo el motor trasero en segundos.</p>
          </button>
        </div>
      </section>

      <!-- STEP 2 -->
      <section id="step-2" class="hidden">
        <h1>Activar Opciones de Desarrollador</h1>
        <p class="subtitle">Necesario una sola vez en tu Infinix NOTE 60 Pro para habilitar la conexión directa.</p>
        <div class="two-col">
          <div class="inst-list">
            <div class="inst-item"><span class="inst-num">1</span><span>Abre <strong>Ajustes</strong> en tu Infinix.</span></div>
            <div class="inst-item"><span class="inst-num">2</span><span>Toca <strong>Mi teléfono</strong> (primera opción arriba).</span></div>
            <div class="inst-item"><span class="inst-num">3</span><span>Busca <strong>Número de compilación</strong> y tócalo <strong>7 veces seguidas</strong>.</span></div>
            <div class="inst-item"><span class="inst-num">4</span><span>Ingresa tu PIN o patrón hasta ver <em>"Ya eres desarrollador"</em>.</span></div>
          </div>
          <div class="mockup-box">
            <svg width="210" height="290" viewBox="0 0 210 290" fill="none" aria-label="Infinix XOS Mi teléfono">
              <rect x="8" y="6" width="194" height="278" rx="24" fill="#111113" stroke="#3f3f46" stroke-width="2"/>
              <rect x="18" y="20" width="174" height="250" rx="16" fill="#18181b"/>
              <circle cx="105" cy="14" r="2.5" fill="#27272a"/>
              <text x="30" y="46" fill="#f4f4f5" font-size="12" font-weight="600">← Mi teléfono</text>
              <rect x="28" y="60" width="154" height="36" rx="8" fill="#222226"/>
              <text x="38" y="75" fill="#a1a1aa" font-size="9.5">Modelo</text>
              <text x="38" y="88" fill="#f4f4f5" font-size="10.5" font-weight="600">Infinix NOTE 60 Pro</text>
              <rect x="28" y="104" width="154" height="36" rx="8" fill="#222226"/>
              <text x="38" y="119" fill="#a1a1aa" font-size="9.5">Versión de XOS</text>
              <text x="38" y="132" fill="#f4f4f5" font-size="10.5">XOS 15</text>
              <rect x="28" y="148" width="154" height="36" rx="8" fill="#222226"/>
              <text x="38" y="163" fill="#a1a1aa" font-size="9.5">Versión de Android</text>
              <text x="38" y="176" fill="#f4f4f5" font-size="10.5">16</text>
              <rect x="26" y="194" width="158" height="44" rx="8" fill="#27272a" stroke="#f4f4f5" stroke-width="1.5"/>
              <text x="36" y="211" fill="#f4f4f5" font-size="10.5" font-weight="600">Número de compilación</text>
              <text x="36" y="226" fill="#a1a1aa" font-size="9">Tocar 7 veces aquí</text>
              <circle cx="163" cy="216" r="14" fill="rgba(244,244,245,0.14)" class="pulse-svg"/>
              <text x="163" y="220" fill="#f4f4f5" font-size="10" font-weight="700" text-anchor="middle">×7</text>
            </svg>
            <div class="mockup-caption">Menú Ajustes → Mi teléfono en XOS</div>
          </div>
        </div>
      </section>

      <!-- STEP 3 -->
      <section id="step-3" class="hidden">
        <h1>Activar Depuración USB</h1>
        <p class="subtitle">Permite instalar MatrixOS y encender el controlador de los 288 LEDs desde el cable.</p>
        <div class="two-col">
          <div class="inst-list">
            <div class="inst-item"><span class="inst-num">1</span><span>Vuelve a <strong>Ajustes</strong>, baja hasta <strong>Sistema</strong> y abre <strong>Opciones de desarrollador</strong>.</span></div>
            <div class="inst-item"><span class="inst-num">2</span><span>Activa el interruptor <strong>Depuración USB</strong> y confirma tocando <strong>Aceptar</strong>.</span></div>
            <div class="inst-item"><span class="inst-num">3</span><span><em>Nota:</em> si más abajo ves <strong>Instalar vía USB</strong> o <strong>Desactivar monitoreo de permisos</strong>, actívalo si tu teléfono bloquea la instalación.</span></div>
          </div>
          <div class="mockup-box">
            <svg width="210" height="290" viewBox="0 0 210 290" fill="none" aria-label="XOS Depuración USB">
              <rect x="8" y="6" width="194" height="278" rx="24" fill="#111113" stroke="#3f3f46" stroke-width="2"/>
              <rect x="18" y="20" width="174" height="250" rx="16" fill="#18181b"/>
              <text x="30" y="46" fill="#f4f4f5" font-size="11.5" font-weight="600">← Opciones desarrollador</text>
              <rect x="28" y="62" width="154" height="44" rx="8" fill="#27272a" stroke="#52525b"/>
              <text x="36" y="81" fill="#f4f4f5" font-size="10.5" font-weight="600">Depuración USB</text>
              <text x="36" y="95" fill="#a1a1aa" font-size="8.5">Modo depuración conectado</text>
              <rect x="148" y="75" width="28" height="16" rx="8" fill="#22c55e"/>
              <circle cx="168" cy="83" r="6" fill="#f4f4f5"/>

              <rect x="28" y="128" width="154" height="106" rx="10" fill="#222226" stroke="#52525b"/>
              <text x="40" y="150" fill="#f4f4f5" font-size="10" font-weight="600">¿Permitir depuración USB?</text>
              <text x="40" y="168" fill="#a1a1aa" font-size="8.5">La depuración USB solo debe</text>
              <text x="40" y="180" fill="#a1a1aa" font-size="8.5">usarse para desarrollo...</text>
              <rect x="114" y="198" width="56" height="22" rx="6" fill="#f4f4f5"/>
              <text x="142" y="213" fill="#09090b" font-size="9.5" font-weight="700" text-anchor="middle">Aceptar</text>
            </svg>
            <div class="mockup-caption">Activa Depuración USB y pulsa Aceptar</div>
          </div>
        </div>
      </section>

      <!-- STEP 4 -->
      <section id="step-4" class="hidden">
        <h1 id="s4-title">Conectar teléfono</h1>
        <p class="subtitle" id="s4-sub">Detectando conexión USB automáticamente en segundo plano.</p>

        <div class="cable-diagram">
          <div class="node-box">
            <div class="node-icon">💻</div>
            <div>
              <div style="font-weight:600;font-size:13px;" id="diag-pc-name">Computadora</div>
              <div style="font-size:11.5px;color:var(--dim);" id="diag-pc-adb">Conector listo</div>
            </div>
          </div>
          <div class="wire-track">
            <div class="wire-line" id="wire-l"></div>
            <div class="wire-badge" id="wire-badge">Esperando cable</div>
            <div class="wire-line" id="wire-r"></div>
          </div>
          <div class="node-box" style="justify-content:flex-end;text-align:right;">
            <div>
              <div style="font-weight:600;font-size:13px;" id="diag-ph-name">Infinix NOTE 60 Pro</div>
              <div style="font-size:11.5px;color:var(--dim);" id="diag-ph-sub">Desconectado</div>
            </div>
            <div class="node-icon">📱</div>
          </div>
        </div>

        <div id="s4-driver-warn" class="alert-box alert-warn hidden">
          <div>
            <strong style="display:block;margin-bottom:4px;">Falta driver USB en Windows</strong>
            <span style="font-size:12.5px;color:var(--muted);" id="s4-driver-detail">Windows reportó un dispositivo Android sin controlador.</span>
          </div>
          <div style="display:flex;gap:8px;flex-shrink:0;">
            <button class="btn btn-secondary btn-sm" id="btn-s4-guide">Guía oficial</button>
            <button class="btn btn-primary btn-sm" id="btn-s4-winupd">Windows Update</button>
          </div>
        </div>

        <div id="s4-unauth-box" class="card hidden" style="display:flex;align-items:center;justify-content:space-between;gap:18px;">
          <div>
            <h3 style="margin:0 0 6px;font-size:15px;">Autoriza la conexión en tu celular</h3>
            <p style="margin:0;font-size:13px;color:var(--muted);line-height:1.5;">Mira la pantalla de tu Infinix ahora, marca <strong>Permitir siempre desde esta computadora</strong> y toca <strong>PERMITIR</strong>.</p>
          </div>
          <svg width="245" height="122" viewBox="0 0 245 122" fill="none" style="flex-shrink:0;" aria-label="Diálogo Permitir depuración USB">
            <rect x="2" y="2" width="241" height="118" rx="12" fill="#141416" stroke="#f59e0b"/>
            <text x="16" y="26" fill="#f4f4f5" font-size="11.5" font-weight="600">¿Permitir depuración USB?</text>
            <text x="16" y="42" fill="#a1a1aa" font-size="9">Huella RSA de esta computadora:</text>
            <rect x="16" y="54" width="14" height="14" rx="3" fill="#22c55e"/>
            <path d="M19.5 61l2.5 2.5 4.5-4.5" stroke="#09090b" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"/>
            <text x="36" y="64.5" fill="#f4f4f5" font-size="9.5">Permitir siempre desde esta PC</text>
            <path d="M138 94h24m-5-4l5 4-5 4" stroke="#f59e0b" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"/>
            <rect x="168" y="82" width="62" height="24" rx="6" fill="#f4f4f5"/>
            <text x="199" y="97.5" fill="#09090b" font-size="10" font-weight="700" text-anchor="middle">PERMITIR</text>
          </svg>
        </div>

        <div id="s4-connected-box" class="hidden">
          <div id="s4-model-warn" class="alert-box alert-warn hidden" style="margin-bottom:12px;">
            <div>
              <strong>Modelo diferente detectado</strong>
              <div style="font-size:12.5px;color:var(--muted);margin-top:2px;" id="s4-model-warn-txt"></div>
            </div>
          </div>
          <div class="spec-grid">
            <div class="spec-item"><div class="spec-k">Modelo</div><div class="spec-v" id="spec-model">-</div></div>
            <div class="spec-item"><div class="spec-k">Android / Batería</div><div class="spec-v" id="spec-android">-</div></div>
            <div class="spec-item"><div class="spec-k">App MatrixOS</div><div class="spec-v" id="spec-app">-</div></div>
            <div class="spec-item"><div class="spec-k">Motor de 288 LEDs</div><div class="spec-v" id="spec-daemon">-</div></div>
          </div>
        </div>

        <details id="s4-help">
          <summary>¿No aparece tu teléfono?</summary>
          <ul class="help-ul">
            <li>Usa un cable USB que transfiera datos (muchos cables incluidos en accesorios solo cargan).</li>
            <li>Desbloquea la pantalla del teléfono y elige <strong>Transferencia de archivos</strong> si aparece la notificación USB.</li>
            <li>Conecta directamente a un puerto USB principal del computador (evita hubs o adaptadores).</li>
            <li>En Windows, revisa <strong>Windows Update → Actualizaciones opcionales</strong> por drivers Android pendientes.</li>
          </ul>
        </details>
      </section>

      <!-- STEP 5 -->
      <section id="step-5" class="hidden">
        <h1 id="s5-title">Instalando y activando</h1>
        <p class="subtitle" id="s5-sub">Mantén el cable conectado hasta completar la prueba visual en la parte trasera.</p>

        <div class="lin-prog-track"><div class="lin-prog-fill" id="s5-prog"></div></div>

        <div class="step5-grid">
          <div class="task-list" id="s5-tasks"></div>
          <div class="matrix-preview-card">
            <div style="font-size:11.5px;font-weight:600;color:var(--muted);">Vista previa 288 LEDs</div>
            <div class="led-grid" id="led-preview"></div>
            <div style="font-size:11px;color:var(--dim);text-align:center;" id="led-caption">En espera...</div>
          </div>
        </div>

        <div id="s5-result-ok" class="alert-box hidden" style="margin-top:14px;border-color:rgba(34,197,94,0.45);">
          <div>
            <strong id="s5-ok-title">¡Todo listo! Ya puedes desconectar el cable USB.</strong>
            <div style="font-size:12.5px;color:var(--muted);margin-top:4px;" id="s5-ok-desc">Abre MatrixOS en tu celular y activa el interruptor 'Pantalla Trasera'. Si reinicias el teléfono, usa 'Solo reactivar tras reiniciar'.</div>
          </div>
        </div>

        <div id="s5-result-err" class="alert-box alert-err hidden" style="margin-top:14px;">
          <div>
            <strong>Se detuvo la operación</strong>
            <div style="font-size:12.5px;color:var(--muted);margin-top:4px;" id="s5-err-msg"></div>
          </div>
        </div>

        <details id="s5-log-drawer">
          <summary style="display:flex;align-items:center;justify-content:space-between;">
            <span>Registro técnico</span>
            <button class="btn btn-secondary btn-sm" id="btn-copy-log" type="button">Copiar log</button>
          </summary>
          <pre class="logs" id="s5-logs">Sin registros todavía.</pre>
        </details>
      </section>
    </main>

    <!-- BOTTOM ACTION BAR -->
    <footer class="bottom-bar">
      <div>
        <button class="btn btn-secondary hidden" id="btn-bottom-back">← Atrás</button>
      </div>
      <div style="display:flex;gap:10px;align-items:center;">
        <button class="btn btn-secondary hidden" id="btn-bottom-retry">Reintentar</button>
        <button class="btn btn-primary" id="btn-bottom-next">Siguiente →</button>
      </div>
    </footer>
  </div>
</div>

<!-- IN-APP CONFIRM MODAL -->
<div class="modal-backdrop hidden" id="modal-confirm">
  <div class="modal-box">
    <h3 id="modal-title">Confirmar acción</h3>
    <p id="modal-desc"></p>
    <div class="modal-actions">
      <button class="btn btn-secondary" id="modal-cancel">Cancelar</button>
      <button class="btn btn-primary" id="modal-ok">Continuar</button>
    </div>
  </div>
</div>

<script>
(function() {
  const params = new URLSearchParams(window.location.search);
  const TOKEN = params.get("token") || "";
  const INITIAL_MODE = params.get("mode") || "install";

  let currentStep = 1;
  let mode = INITIAL_MODE === "reactivate" ? "reactivate" : "install";
  let preflight = null;
  let connectedSerial = "";
  let jobSnapshot = null;
  let jobTimer = null;
  let pollTimer = null;
  let closed = false;

  document.addEventListener("contextmenu", (e) => {
    if (!e.target.closest("pre.logs")) e.preventDefault();
  });

  function apiFetch(path, opts = {}) {
    const headers = Object.assign({}, opts.headers || {}, { "X-Token": TOKEN });
    return fetch(path, Object.assign({}, opts, { headers }));
  }

  function isCutCorner(x, y) {
    if (y === 0 || y === 14) return x < 2 || x > 17;
    if (y === 1 || y === 13) return x < 1 || x > 18;
    return false;
  }

  function buildLedPreview() {
    const grid = document.getElementById("led-preview");
    grid.textContent = "";
    for (let y = 0; y < 15; y++) {
      for (let x = 0; x < 20; x++) {
        const cell = document.createElement("div");
        cell.className = "led-cell" + (isCutCorner(x, y) ? " cut" : "");
        cell.dataset.x = String(x);
        cell.dataset.y = String(y);
        grid.appendChild(cell);
      }
    }
  }

  function renderLedCheck(active) {
    const checkSet = new Set([
      "3,8","4,9","5,10","6,11","7,12","8,11","9,10","10,9","11,8","12,7","13,6","14,5","15,4","16,3",
      "3,7","4,8","5,9","6,10","7,11","8,10","9,9","10,8","11,7","12,6","13,5","14,4","15,3","16,2"
    ]);
    const cells = document.querySelectorAll("#led-preview .led-cell:not(.cut)");
    cells.forEach((cell) => {
      const x = Number(cell.dataset.x);
      const y = Number(cell.dataset.y);
      cell.classList.remove("on", "dim");
      if (!active) return;
      if (checkSet.has(x + "," + y)) cell.classList.add("on");
      else if ((y === 0 || y === 14) && x >= 2 && x <= 17) cell.classList.add("dim");
    });
  }

  function openExternal(url) {
    apiFetch("/api/open-url", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ url })
    }).catch(() => {});
  }

  function showConfirm(title, desc) {
    return new Promise((resolve) => {
      const back = document.getElementById("modal-confirm");
      document.getElementById("modal-title").textContent = title;
      document.getElementById("modal-desc").textContent = desc;
      back.classList.remove("hidden");
      const cleanup = (val) => {
        back.classList.add("hidden");
        resolve(val);
      };
      document.getElementById("modal-cancel").onclick = () => cleanup(false);
      document.getElementById("modal-ok").onclick = () => cleanup(true);
    });
  }

  function setStep(n) {
    currentStep = n;
    for (let i = 1; i <= 5; i++) {
      document.getElementById("step-" + i).classList.toggle("hidden", i !== n);
    }
    document.querySelectorAll(".nav-step").forEach((el) => {
      const s = Number(el.dataset.step);
      el.classList.toggle("active", s === n);
      el.classList.toggle("done", s < n);
    });

    if (n === 4 && preflight && preflight.adb && preflight.adb.status === "missing") {
      apiFetch("/api/install-adb", { method: "POST" }).catch(() => {});
    }
    updateBottomBar();
  }

  function updateBottomBar() {
    const backBtn = document.getElementById("btn-bottom-back");
    const nextBtn = document.getElementById("btn-bottom-next");
    const retryBtn = document.getElementById("btn-bottom-retry");

    retryBtn.classList.add("hidden");
    backBtn.classList.toggle("hidden", currentStep === 1 || (currentStep === 5 && jobSnapshot && jobSnapshot.running));

    if (currentStep === 1) {
      nextBtn.disabled = false;
      nextBtn.textContent = mode === "reactivate" ? "Continuar con reactivación →" : "Siguiente →";
    } else if (currentStep === 2 || currentStep === 3) {
      nextBtn.disabled = false;
      nextBtn.textContent = "Siguiente →";
    } else if (currentStep === 4) {
      nextBtn.disabled = !connectedSerial;
      if (mode === "reactivate") nextBtn.textContent = "Reactivar ahora";
      else if (mode === "uninstall") nextBtn.textContent = "Desinstalar y restaurar";
      else nextBtn.textContent = "Instalar y activar";
    } else if (currentStep === 5) {
      const st = jobSnapshot ? jobSnapshot.status : "idle";
      if (st === "success") {
        nextBtn.disabled = false;
        nextBtn.textContent = "Finalizar y cerrar";
      } else if (st === "error") {
        retryBtn.classList.remove("hidden");
        nextBtn.disabled = false;
        nextBtn.textContent = "Cerrar";
      } else {
        nextBtn.disabled = true;
        nextBtn.textContent = "Ejecutando...";
      }
    }
  }

  function applyPreflight(d) {
    preflight = d;
    const adb = d.adb || {};
    const drv = d.drivers || {};
    const apk = d.apk || {};
    const ph = d.phone || {};

    // Sidebar USB card
    const sDot = document.getElementById("side-usb-dot");
    const sTitle = document.getElementById("side-usb-title");
    const sSub = document.getElementById("side-usb-sub");
    sDot.className = "dot";
    if (ph.state === "connected") {
      sDot.classList.add("dot-ok");
      sTitle.textContent = ph.is_infinix_note_60_pro ? "NOTE 60 Pro conectado" : (ph.friendly_name || "Teléfono conectado");
      sSub.textContent = ph.matrixos_installed ? (ph.daemon_active ? "MatrixOS y motor activos" : "MatrixOS instalado") : "Listo para instalar";
    } else if (ph.state === "unauthorized") {
      sDot.classList.add("dot-warn");
      sTitle.textContent = "Autoriza en tu celular";
      sSub.textContent = "Pulsa Permitir en tu Infinix";
    } else {
      sDot.classList.add("dot-muted");
      sTitle.textContent = "Sin teléfono";
      sSub.textContent = "Conecta tu Infinix por USB";
    }

    // Step 1 table
    document.getElementById("diag-os").textContent = (d.os && d.os.label) || "-";
    document.getElementById("diag-pc-name").textContent = (d.os && d.os.label) || "Computadora";

    const adbDot = document.getElementById("diag-adb-dot");
    const adbText = document.getElementById("diag-adb-text");
    const prepBtn = document.getElementById("btn-prep-adb");
    adbDot.className = "dot";
    if (adb.status === "ready") {
      adbDot.classList.add("dot-ok");
      adbText.textContent = "Listo";
      prepBtn.classList.add("hidden");
      document.getElementById("diag-pc-adb").textContent = "Conector USB listo";
    } else if (adb.status === "downloading") {
      adbDot.classList.add("dot-warn");
      const mbStr = adb.total_mb > 0 ? ` (${adb.downloaded_mb}/${adb.total_mb} MB)` : "";
      adbText.textContent = `Descargando ${adb.progress || 0}%${mbStr}`;
      prepBtn.classList.add("hidden");
      document.getElementById("diag-pc-adb").textContent = `Descargando ${adb.progress || 0}%`;
    } else if (adb.status === "error") {
      adbDot.classList.add("dot-err");
      adbText.textContent = adb.error || "Error al descargar";
      prepBtn.classList.remove("hidden");
      prepBtn.textContent = "Reintentar";
      document.getElementById("diag-pc-adb").textContent = "Error de conector";
    } else {
      adbDot.classList.add("dot-warn");
      adbText.textContent = "Falta preparar (~10 MB)";
      prepBtn.classList.remove("hidden");
      prepBtn.textContent = "Preparar ahora";
      document.getElementById("diag-pc-adb").textContent = "Pendiente de preparar";
    }

    const drvDot = document.getElementById("diag-drv-dot");
    const drvText = document.getElementById("diag-drv-text");
    const drvBtn = document.getElementById("btn-win-drv");
    drvDot.className = "dot";
    if (drv.needs_driver) {
      drvDot.classList.add("dot-warn");
      drvText.textContent = drv.label || "Falta driver USB";
      drvBtn.classList.remove("hidden");
    } else {
      drvDot.classList.add("dot-ok");
      drvText.textContent = drv.label || "OK";
      drvBtn.classList.add("hidden");
    }

    const apkDot = document.getElementById("diag-apk-dot");
    const apkText = document.getElementById("diag-apk-text");
    apkDot.className = "dot";
    if (apk.ready) {
      apkDot.classList.add("dot-ok");
      apkText.textContent = `Verificado (${apk.size_mb} MB)`;
    } else {
      apkDot.classList.add("dot-err");
      apkText.textContent = "No encontrado";
    }

    const phDot = document.getElementById("diag-phone-dot");
    const phText = document.getElementById("diag-phone-text");
    phDot.className = "dot";
    if (ph.state === "connected") {
      phDot.classList.add("dot-ok");
      phText.textContent = `${ph.friendly_name} · Batería ${ph.battery_pct ?? "-"}%`;
    } else if (ph.state === "unauthorized") {
      phDot.classList.add("dot-warn");
      phText.textContent = "Esperando permiso en pantalla";
    } else {
      phDot.classList.add("dot-muted");
      phText.textContent = "No conectado";
    }

    // Smart recommendation banner
    const smart = document.getElementById("smart-banner");
    const recBadge = document.getElementById("badge-rec");
    const reactCard = document.getElementById("card-reactivate");
    if (ph.state === "connected" && ph.matrixos_installed) {
      smart.classList.remove("hidden");
      recBadge.classList.remove("hidden");
      reactCard.classList.add("recommended");
      document.getElementById("smart-title").textContent = ph.daemon_active
        ? `${ph.friendly_name} conectado — MatrixOS y motor ya activos`
        : `${ph.friendly_name} conectado con MatrixOS instalado`;
      document.getElementById("smart-desc").textContent = ph.daemon_active
        ? "Todo está operativo. Puedes actualizar la app o volver a probar la conexión LED."
        : "El motor trasero está detenido (por reinicio del teléfono). Reactívalo en 1 clic.";
    } else {
      smart.classList.add("hidden");
      recBadge.classList.add("hidden");
      reactCard.classList.remove("recommended");
    }

    // Step 4 updates
    const s4Title = document.getElementById("s4-title");
    const s4Sub = document.getElementById("s4-sub");
    if (mode === "reactivate") {
      s4Title.textContent = "Conectar teléfono para reactivar";
      s4Sub.textContent = "En cuanto esté autorizado podrás encender el motor trasero sin reinstalar.";
    } else if (mode === "uninstall") {
      s4Title.textContent = "Conectar teléfono para desinstalar";
      s4Sub.textContent = "Se restaurará la iluminación trasera original de fábrica.";
    } else {
      s4Title.textContent = "Conectar teléfono";
      s4Sub.textContent = "Conecta tu Infinix NOTE 60 Pro por cable USB que transfiera datos.";
    }

    const wireL = document.getElementById("wire-l");
    const wireR = document.getElementById("wire-r");
    const wireBadge = document.getElementById("wire-badge");
    const phName = document.getElementById("diag-ph-name");
    const phSub = document.getElementById("diag-ph-sub");
    wireL.className = "wire-line";
    wireR.className = "wire-line";

    const unauthBox = document.getElementById("s4-unauth-box");
    const connBox = document.getElementById("s4-connected-box");
    const drvWarn = document.getElementById("s4-driver-warn");

    if (drv.needs_driver && ph.state !== "connected") {
      drvWarn.classList.remove("hidden");
      document.getElementById("s4-driver-detail").textContent = drv.detail || drv.label;
    } else {
      drvWarn.classList.add("hidden");
    }

    if (ph.state === "connected") {
      connectedSerial = ph.serial || "";
      wireL.classList.add("ok");
      wireR.classList.add("ok");
      wireBadge.textContent = "Conectado";
      phName.textContent = ph.friendly_name || "Infinix NOTE 60 Pro";
      phSub.textContent = "Autorizado";
      unauthBox.classList.add("hidden");
      connBox.classList.remove("hidden");

      const modelWarn = document.getElementById("s4-model-warn");
      if (!ph.is_infinix_note_60_pro) {
        modelWarn.classList.remove("hidden");
        document.getElementById("s4-model-warn-txt").textContent = `Se detectó "${ph.model || ph.friendly_name}". MatrixOS está diseñado específicamente para Infinix NOTE 60 Pro.`;
      } else {
        modelWarn.classList.add("hidden");
      }

      document.getElementById("spec-model").textContent = `${ph.friendly_name}${ph.model ? " (" + ph.model + ")" : ""}`;
      document.getElementById("spec-android").textContent = `Android ${ph.android_version || "?"} · ${ph.battery_pct ?? "-"}%`;
      document.getElementById("spec-app").textContent = ph.matrixos_installed ? "Instalada" : "No instalada aún";
      document.getElementById("spec-daemon").textContent = ph.daemon_active ? "Activo (listo)" : (ph.matrixos_installed ? "Detenido (requiere reactivar)" : "Pendiente");
    } else if (ph.state === "unauthorized") {
      connectedSerial = "";
      wireL.classList.add("warn");
      wireR.classList.add("warn");
      wireBadge.textContent = "Falta permiso";
      phName.textContent = "Teléfono encontrado";
      phSub.textContent = "Esperando autorización";
      unauthBox.classList.remove("hidden");
      connBox.classList.add("hidden");
    } else {
      connectedSerial = "";
      wireBadge.textContent = adb.status === "downloading" ? "Preparando USB..." : "Sin conexión";
      phName.textContent = "Infinix NOTE 60 Pro";
      phSub.textContent = "Desconectado";
      unauthBox.classList.add("hidden");
      connBox.classList.add("hidden");
    }

    updateBottomBar();
  }

  async function pollPreflight() {
    if (closed) return;
    try {
      const res = await apiFetch("/api/preflight");
      if (res.ok) applyPreflight(await res.json());
    } catch (_) {}
  }

  async function startJob(chosenMode) {
    if (!connectedSerial) return;
    mode = chosenMode;
    if (mode === "uninstall") {
      const ok = await showConfirm(
        "Desinstalar y restaurar fábrica",
        "Se detendrá MatrixOS, se restaurará la iluminación trasera original de Infinix y se desinstalará la aplicación del teléfono."
      );
      if (!ok) return;
    }

    setStep(5);
    document.getElementById("s5-result-ok").classList.add("hidden");
    document.getElementById("s5-result-err").classList.add("hidden");
    document.getElementById("s5-prog").style.width = "5%";
    renderLedCheck(false);
    document.getElementById("led-caption").textContent = "En espera de prueba visual...";

    if (mode === "uninstall") {
      document.getElementById("s5-title").textContent = "Desinstalando MatrixOS";
      document.getElementById("s5-sub").textContent = "Restaurando la configuración original del teléfono.";
    } else if (mode === "reactivate") {
      document.getElementById("s5-title").textContent = "Reactivando motor trasero";
      document.getElementById("s5-sub").textContent = "Conectando los 288 LEDs sin reinstalar la app.";
    } else {
      document.getElementById("s5-title").textContent = "Instalando y activando";
      document.getElementById("s5-sub").textContent = "Mantén el cable conectado hasta completar la prueba visual en la parte trasera.";
    }

    const res = await apiFetch("/api/start", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ mode, serial: connectedSerial })
    });
    if (!res.ok) {
      const e = await res.json().catch(() => ({}));
      jobSnapshot = { status: "error", running: false, error: e.error || "No se pudo iniciar", steps: [], logs: [] };
      renderJob(jobSnapshot);
      return;
    }
    await pollJob();
    if (jobTimer) clearInterval(jobTimer);
    jobTimer = setInterval(pollJob, 400);
  }

  function renderJob(job) {
    jobSnapshot = job;
    const steps = job.steps || [];
    const container = document.getElementById("s5-tasks");
    container.textContent = "";

    let doneCount = 0;
    let ledStepRunning = false;

    steps.forEach((s, idx) => {
      if (s.state === "done") doneCount += 1;
      if (idx === 3 && s.state === "running") ledStepRunning = true;

      const row = document.createElement("div");
      row.className = "task-row";
      const iconWrap = document.createElement("div");
      iconWrap.className = "task-icon";

      if (s.state === "done") {
        iconWrap.textContent = "✓";
        iconWrap.style.color = "var(--ok)";
      } else if (s.state === "running") {
        const sp = document.createElement("div");
        sp.className = "spin";
        iconWrap.appendChild(sp);
      } else if (s.state === "error") {
        iconWrap.textContent = "!";
        iconWrap.style.color = "var(--err)";
      } else {
        iconWrap.textContent = "·";
        iconWrap.style.color = "var(--dim)";
      }

      const txt = document.createElement("span");
      txt.textContent = s.title || "";
      if (s.state === "pending") txt.style.color = "var(--muted)";

      row.appendChild(iconWrap);
      row.appendChild(txt);
      container.appendChild(row);
    });

    const pct = steps.length ? Math.round((doneCount / steps.length) * 100) : 0;
    document.getElementById("s5-prog").style.width = Math.max(pct, job.running ? 10 : pct) + "%";

    if (ledStepRunning) {
      renderLedCheck(true);
      document.getElementById("led-caption").textContent = "Iluminando ✓ en la parte trasera";
    } else if (job.status === "success" && mode !== "uninstall") {
      renderLedCheck(true);
      document.getElementById("led-caption").textContent = "Prueba de 288 LEDs completada";
    } else {
      renderLedCheck(false);
      document.getElementById("led-caption").textContent = mode === "uninstall" ? "Matriz restaurada a fábrica" : "En espera...";
    }

    document.getElementById("s5-logs").textContent = (job.logs && job.logs.length) ? job.logs.join("\\n") : "Sin registros todavía.";

    if (job.status === "success") {
      if (jobTimer) { clearInterval(jobTimer); jobTimer = null; }
      const okBox = document.getElementById("s5-result-ok");
      okBox.classList.remove("hidden");
      if (mode === "uninstall") {
        document.getElementById("s5-ok-title").textContent = "MatrixOS desinstalado correctamente.";
        document.getElementById("s5-ok-desc").textContent = "La iluminación trasera original quedó restaurada. Ya puedes desconectar el cable USB.";
      } else {
        document.getElementById("s5-ok-title").textContent = "¡Todo listo! Ya puedes desconectar el cable USB.";
        document.getElementById("s5-ok-desc").textContent = "Abre MatrixOS en tu celular y enciende el interruptor 'Pantalla Trasera'. Si algún día reinicias el teléfono, usa 'Solo reactivar tras reiniciar'.";
      }
      pollPreflight();
    } else if (job.status === "error") {
      if (jobTimer) { clearInterval(jobTimer); jobTimer = null; }
      document.getElementById("s5-result-err").classList.remove("hidden");
      document.getElementById("s5-err-msg").textContent = job.error || "Ocurrió un fallo durante el proceso.";
      document.getElementById("s5-log-drawer").open = true;
    }
    updateBottomBar();
  }

  async function pollJob() {
    if (closed) return;
    try {
      const res = await apiFetch("/api/job");
      if (res.ok) renderJob(await res.json());
    } catch (_) {}
  }

  async function shutdownApp() {
    closed = true;
    if (pollTimer) clearInterval(pollTimer);
    if (jobTimer) clearInterval(jobTimer);
    await apiFetch("/api/shutdown", { method: "POST" }).catch(() => {});
    document.body.innerHTML = "<div style='display:grid;place-items:center;height:100vh;color:#a1a1aa;font-family:-apple-system,sans-serif;'>Instalador cerrado. Ya puedes cerrar esta ventana.</div>";
  }

  // Event bindings
  document.querySelectorAll(".nav-step").forEach((el) => {
    el.onclick = () => {
      if (jobSnapshot && jobSnapshot.running) return;
      setStep(Number(el.dataset.step));
    };
  });

  document.getElementById("btn-prep-adb").onclick = () => {
    apiFetch("/api/install-adb", { method: "POST" }).then(pollPreflight).catch(() => {});
  };
  document.getElementById("btn-win-drv").onclick = () => openExternal("ms-settings:windowsupdate-optionalupdates");
  document.getElementById("btn-s4-winupd").onclick = () => openExternal("ms-settings:windowsupdate-optionalupdates");
  document.getElementById("btn-s4-guide").onclick = () => openExternal("https://developer.android.com/studio/run/win-usb");

  document.getElementById("card-install").onclick = () => { mode = "install"; setStep(2); };
  document.getElementById("card-reactivate").onclick = () => { mode = "reactivate"; setStep(4); };
  document.getElementById("btn-smart-reactivate").onclick = () => {
    if (preflight && preflight.phone && preflight.phone.state === "connected") {
      connectedSerial = preflight.phone.serial || "";
      startJob("reactivate");
    }
  };
  document.getElementById("btn-smart-update").onclick = () => {
    if (preflight && preflight.phone && preflight.phone.state === "connected") {
      connectedSerial = preflight.phone.serial || "";
      startJob("install");
    }
  };
  document.getElementById("btn-sidebar-uninstall").onclick = () => {
    if (jobSnapshot && jobSnapshot.running) return;
    mode = "uninstall";
    setStep(4);
  };

  document.getElementById("btn-bottom-back").onclick = () => {
    if (currentStep === 4 && mode !== "install") setStep(1);
    else if (currentStep > 1) setStep(currentStep - 1);
  };
  document.getElementById("btn-bottom-retry").onclick = () => setStep(4);
  document.getElementById("btn-bottom-next").onclick = () => {
    if (currentStep < 4) setStep(currentStep + 1);
    else if (currentStep === 4) startJob(mode);
    else if (currentStep === 5) shutdownApp();
  };

  document.getElementById("btn-copy-log").onclick = async () => {
    const text = document.getElementById("s5-logs").textContent || "";
    try {
      await navigator.clipboard.writeText(text);
      document.getElementById("btn-copy-log").textContent = "Copiado";
      setTimeout(() => { document.getElementById("btn-copy-log").textContent = "Copiar log"; }, 1500);
    } catch (_) {}
  };

  buildLedPreview();
  setStep(mode === "reactivate" ? 4 : 1);
  pollPreflight();
  pollTimer = setInterval(pollPreflight, 1500);
  setInterval(() => {
    if (!closed) apiFetch("/api/heartbeat", { method: "POST", keepalive: true }).catch(() => {});
  }, 3000);
})();
</script>
</body>
</html>
"""


def _make_handler(state: InstallerState, server_ref: dict[str, ThreadingHTTPServer]):
    class InstallerHandler(BaseHTTPRequestHandler):
        def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
            return

        def _extract_token(self, parsed: urllib.parse.ParseResult) -> str:
            hdr = self.headers.get("X-Token", "")
            if hdr:
                return hdr
            qs = urllib.parse.parse_qs(parsed.query)
            return qs.get("token", [""])[0]

        def _is_authorized(self, parsed: urllib.parse.ParseResult) -> bool:
            return secrets.compare_digest(self._extract_token(parsed), state.token)

        def _send_json(self, code: int, payload: dict[str, Any]) -> None:
            raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def _send_html(self, code: int, html: str) -> None:
            raw = html.encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def _read_json_body(self) -> dict[str, Any]:
            length = int(self.headers.get("Content-Length") or "0")
            raw = self.rfile.read(min(length, 16384))
            try:
                data = json.loads(raw.decode("utf-8") or "{}")
                return data if isinstance(data, dict) else {}
            except Exception:
                return {}

        def do_GET(self) -> None:  # noqa: N802
            parsed = urllib.parse.urlparse(self.path)
            if not self._is_authorized(parsed):
                self._send_html(HTTPStatus.FORBIDDEN, "<h1>Acceso no autorizado</h1>")
                return

            if parsed.path == "/":
                state.touch_heartbeat()
                self._send_html(HTTPStatus.OK, HTML_PAGE)
                return

            if parsed.path in ("/api/preflight", "/api/device"):
                state.touch_heartbeat()
                self._send_json(HTTPStatus.OK, state.preflight.get_full_preflight())
                return

            if parsed.path == "/api/job":
                state.touch_heartbeat()
                self._send_json(HTTPStatus.OK, state.get_job_snapshot())
                return

            self._send_json(HTTPStatus.NOT_FOUND, {"error": "Not found"})

        def do_POST(self) -> None:  # noqa: N802
            parsed = urllib.parse.urlparse(self.path)
            if not self._is_authorized(parsed):
                self._send_json(HTTPStatus.FORBIDDEN, {"error": "Unauthorized"})
                return

            if parsed.path == "/api/heartbeat":
                state.touch_heartbeat()
                self._send_json(HTTPStatus.OK, {"ok": True})
                return

            if parsed.path in ("/api/install-adb", "/api/adb/prepare"):
                state.touch_heartbeat()
                self._send_json(HTTPStatus.OK, state.preflight.start_adb_install())
                return

            if parsed.path == "/api/open-url":
                state.touch_heartbeat()
                body = self._read_json_body()
                ok = _open_external_url(str(body.get("url") or ""))
                self._send_json(HTTPStatus.OK, {"ok": ok})
                return

            if parsed.path == "/api/start":
                state.touch_heartbeat()
                body = self._read_json_body()
                mode = str(body.get("mode") or "install")
                if mode not in ("install", "reactivate", "uninstall"):
                    mode = "install"
                serial = str(body.get("serial") or "").strip()
                if not serial:
                    self._send_json(HTTPStatus.BAD_REQUEST, {"error": "No se especificó el teléfono conectado."})
                    return
                ok, msg = state.start_job(mode=mode, serial=serial)
                if not ok:
                    self._send_json(HTTPStatus.CONFLICT, {"error": msg})
                else:
                    self._send_json(HTTPStatus.OK, {"ok": True})
                return

            if parsed.path == "/api/shutdown":
                with state.lock:
                    state.shutdown_requested = True
                self._send_json(HTTPStatus.OK, {"ok": True})
                srv = server_ref.get("server")
                if srv is not None:
                    threading.Thread(target=srv.shutdown, daemon=True).start()
                return

            self._send_json(HTTPStatus.NOT_FOUND, {"error": "Not found"})

    return InstallerHandler


def launch_web(
    reactivate_only: bool = False,
    open_browser: bool = True,
    windowed_host: bool = False,
    inactivity_timeout: float = 15.0,
) -> int:
    token = secrets.token_hex(16)
    state = InstallerState(token=token)
    server_ref: dict[str, ThreadingHTTPServer] = {}
    handler_cls = _make_handler(state, server_ref)
    server = ThreadingHTTPServer(("127.0.0.1", 0), handler_cls)
    server.daemon_threads = True
    server_ref["server"] = server
    port = server.server_address[1]

    mode_qs = "&mode=reactivate" if reactivate_only else ""
    url = f"http://127.0.0.1:{port}/?token={token}{mode_qs}"
    print(f"READY {url}", flush=True)
    sys.stdout.flush()

    stop_watchdog = threading.Event()

    def watchdog() -> None:
        while not stop_watchdog.wait(1.0):
            with state.lock:
                if state.shutdown_requested:
                    break
                idle_for = time.monotonic() - state.last_heartbeat
                busy = state.job_running
                seen = state.seen_heartbeat
            # En modo host nativo (--windowed), dar margen inicial antes del primer heartbeat;
            # tras el primer heartbeat o si cerró la ventana, apagar tras inactivity_timeout.
            effective_timeout = inactivity_timeout if (seen or not windowed_host) else max(inactivity_timeout, 30.0)
            if not busy and idle_for > effective_timeout:
                server.shutdown()
                break

    threading.Thread(target=watchdog, daemon=True).start()

    if open_browser:
        threading.Thread(target=lambda: _open_dedicated_window_or_browser(url), daemon=True).start()

    try:
        server.serve_forever(poll_interval=0.5)
    except KeyboardInterrupt:
        pass
    finally:
        stop_watchdog.set()
        server.server_close()

    return 0
