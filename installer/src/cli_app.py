from __future__ import annotations

import sys
import time
from typing import Optional

from adb_manager import AdbDeviceInfo, ensure_adb_available
from matrix_workflow import (
    EmbeddedApkExtractor,
    pick_primary_device,
    run_install_or_reactivate,
    run_uninstall,
)


def _banner(step: int, title: str) -> None:
    print("\n" + "=" * 60)
    print(f"  Paso {step} de 5 — {title}")
    print("=" * 60)


def _wait_for_authorized_device(adb_path: str) -> AdbDeviceInfo:
    last_state: Optional[str] = None
    while True:
        dev = pick_primary_device(adb_path)
        if dev is None:
            if last_state != "none":
                print("\n[!] Conecta tu Infinix a la computadora con el cable USB.")
                print("    Si aparece un aviso en el celular, elige 'Transferencia de archivos'.")
                last_state = "none"
        elif dev.state == "unauthorized":
            if last_state != "unauthorized":
                print("\n[!] ¡Teléfono encontrado! Mira la pantalla de tu Infinix ahora,")
                print("    marca 'Permitir siempre desde esta computadora' y toca PERMITIR.")
                last_state = "unauthorized"
        elif dev.state == "device":
            print(f"\n[✓] ¡Listo! Conectado a {dev.friendly_name}")
            if not dev.is_infinix_note_60_pro:
                print(f"    Aviso: modelo detectado ({dev.model}). Está optimizado para Infinix NOTE 60 Pro.")
            return dev
        time.sleep(1.5)


def run_self_test() -> int:
    print("=== MatrixOS Instalador CLI — Self-Test ===")
    ext = EmbeddedApkExtractor()
    try:
        apk = ext.extract_apk()
        print(f"[✓] APK embebido extraído correctamente: {apk} ({apk.stat().st_size:,} bytes)")
    finally:
        ext.cleanup()
        print("[✓] Carpeta temporal limpiada tras extracción.")

    adb = ensure_adb_available()
    print(f"[✓] Conexión USB disponible: {adb}")

    dev = pick_primary_device(adb)
    if not dev or dev.state != "device":
        print(f"[!] Teléfono no autorizado o desconectado (estado={dev.state if dev else 'ninguno'}).")
        return 1
    print(f"[✓] Teléfono detectado: {dev.friendly_name} (serial={dev.serial}, model={dev.model})")

    titles = [
        "Instalando MatrixOS",
        "Configurando permisos automáticos",
        "Encendiendo el motor de la pantalla trasera",
        "Comprobando conexión con los 288 LEDs",
        "Abriendo MatrixOS en el teléfono",
    ]
    logs: list[str] = []

    def step_cb(idx: int, st: str) -> None:
        if st == "done":
            print(f"  [✓] {titles[idx]}")
        elif st == "running":
            print(f"  [◉] {titles[idx]}...")

    run_install_or_reactivate(
        adb_path=adb,
        serial=dev.serial,
        reactivate_only=True,
        step_cb=step_cb,
        log_cb=logs.append,
    )
    print("[✓] Self-test de reactivación y prueba visual de LEDs completado con éxito.")
    return 0


def launch_cli(reactivate_only: bool = False) -> int:
    if not reactivate_only:
        _banner(1, "Instalador de MatrixOS para Infinix NOTE 60 Pro")
        print("Requisitos:")
        print("  • Cable USB que transfiera datos")
        print("  • Tu Infinix NOTE 60 Pro desbloqueado")
        print("  • 2 minutos\n")
        print("Elige una opción:")
        print("  1) Instalar MatrixOS (guía paso a paso)")
        print("  2) Ya lo tengo instalado — Solo reactivar después de reiniciar")
        print("  3) Desinstalar y volver a fábrica")
        choice = input("\nEscribe 1, 2 o 3 y presiona Enter [1]: ").strip() or "1"
    else:
        choice = "2"

    mode = {"1": "install", "2": "reactivate", "3": "uninstall"}.get(choice, "install")

    if mode == "install":
        _banner(2, "Activar Opciones de Desarrollador (Infinix XOS)")
        print("1. Abre Ajustes (⚙️) en tu Infinix.")
        print("2. Entra en Mi teléfono (arriba del todo).")
        print("3. Busca Número de compilación y tócalo 7 veces seguidas rápido.")
        print("4. Si te pide tu PIN o patrón, ingrésalo hasta ver 'Ya eres desarrollador'.")
        input("\nPresiona Enter cuando ya lo hayas hecho...")

        _banner(3, "Activar Depuración USB")
        print("1. Vuelve a Ajustes y baja hasta Sistema.")
        print("2. Entra en Opciones de desarrollador.")
        print("3. Baja hasta Depuración USB y actívala (toca Aceptar en el aviso).")
        print("4. Nota: Si ves 'Instalar vía USB', actívalo si te bloquea la instalación.")
        input("\nPresiona Enter cuando ya hayas activado Depuración USB...")

    _banner(4, "Conectar el cable USB")

    def dl_prog(done: int, total: int, msg: str) -> None:
        if total > 0:
            pct = int((done * 100) / total)
            sys.stdout.write(f"\r{msg} {pct}%")
            sys.stdout.flush()

    adb = ensure_adb_available(progress_cb=dl_prog)
    print("\n[✓] Herramienta de conexión lista.")
    dev = _wait_for_authorized_device(adb)

    if mode == "uninstall":
        confirm = input("\n¿Seguro que deseas desinstalar MatrixOS y volver a fábrica? (s/N): ").strip().lower()
        if confirm != "s":
            print("Cancelado.")
            return 0
        run_uninstall(adb, dev.serial, print)
        print("\n[✓] MatrixOS desinstalado correctamente.")
        return 0

    _banner(5, "Instalación automática y prueba en los 288 LEDs")
    if mode == "install":
        input("Presiona Enter para comenzar a instalar y activar MatrixOS...")
    else:
        input("Presiona Enter para reactivar MatrixOS ahora...")

    step_names = [
        "Instalando MatrixOS en el teléfono",
        "Configurando permisos automáticos",
        "Encendiendo el motor de la pantalla trasera",
        "Comprobando conexión con los 288 LEDs (mira atrás)",
        "Abriendo MatrixOS en el teléfono",
    ]
    logs: list[str] = []

    def step_cb(idx: int, st: str) -> None:
        if st == "running":
            print(f"  [◉] {step_names[idx]}...")
        elif st == "done":
            print(f"  [✓] {step_names[idx]}")

    try:
        run_install_or_reactivate(
            adb_path=adb,
            serial=dev.serial,
            reactivate_only=(mode == "reactivate"),
            step_cb=step_cb,
            log_cb=logs.append,
        )
    except Exception as exc:
        print(f"\n[✗] Error: {exc}")
        show = input("¿Ver detalles técnicos? (s/N): ").strip().lower()
        if show == "s":
            print("\n".join(logs))
        return 1

    print("\n¡Todo listo! Ya puedes desconectar el cable USB.")
    print("Abre MatrixOS en tu celular y enciende el interruptor 'Pantalla Trasera'.")
    print("Recordatorio: si reinicias tu teléfono algún día, abre de nuevo este instalador y elige 'Solo reactivar'.")
    return 0
