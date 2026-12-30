# MatrixOS — Infinix NOTE 60 Pro

Control avanzado y motor gráfico nativo para el **Active Matrix Display** (`20×15` / `288` LEDs físicos) del **Infinix NOTE 60 Pro** (`X6878`), sin necesidad de root.

Incluye la aplicación Android (`com.matrixos.note60`) y un **instalador de escritorio multiplataforma** (macOS, Windows y Linux) con el APK embebido, pensado para instalar, reactivar tras reinicios o restaurar de fábrica en pocos clics.

---

## Descarga rápida (Usuarios finales)

Ve a la pestaña **[Releases](../../releases)** y descarga **`MatrixOS_Instalador_Universal.zip`**:

- **macOS:** descomprime y haz doble clic en **`MatrixOS Instalador.app`** (ventana nativa `Cocoa + WKWebView`, sin abrir Safari ni Terminal).
- **Windows:** descomprime y haz doble clic en **`Abrir_en_Windows.bat`** (abre ventana dedicada sin barra de direcciones, instala Python vía `winget` si falta y descarga Platform-Tools automáticamente).
- **Linux:** ejecuta `./Abrir_en_Linux.sh` (o `python3 MatrixOS_Instalador.pyz`).

> **Nota sobre reinicios:** como Android detiene los procesos de depuración (`uid=2000`) al reiniciar el teléfono, si algún día reinicias tu Infinix abre de nuevo el instalador y elige **"Ya lo tengo instalado — Solo reactivar después de reiniciar"**.

---

## Características principales

### App Android (`app/`)
- **Motor gráfico `20×15` (`MatrixEngine`)**: mapeo exacto a los `288` LEDs físicos (excluyendo las `12` esquinas recortadas), brillo de 8 bits (`0..255`), deduplicación de frames y keep-alive eficiente.
- **Acceso directo al HAL (`vendor.hardware.tranled.ITranLed/default`)**: mediante `MatrixAdbDaemon` integrado (`uid=2000` en `127.0.0.1:19288`) o Shizuku (`MatrixLedUserService`).
- **Active Matrix Studio (`StudioScreen`)**: editor pixel art en vivo, conversor de GIF/video (`GifDecoder` / `MediaConverter`) e inyección en `SharedLedDatabaseProvider`.
- **Módulos inteligentes**:
  - **Ultimate AOD** con detección de teléfono boca abajo (`DevicePostureMonitor`).
  - **Monitor de carga real** (`ChargingMonitorController`).
  - **Notificaciones inteligentes** (`MatrixNotificationListenerService`) y progreso de descargas/reproducción.
  - **Navegación Google Maps**, **HUD del sistema**, **Visualizador de audio** (`AudioVisualizerController`), **Micro-Arcade** por inclinación (`TiltInputMapper` / `ArcadeController`), **Herramientas** y **Servidor Webhook HTTP local** (`LocalWebhookServer`).

### Instalador multiplataforma (`installer/`)
- **100% librería estándar de Python 3** (cero dependencias `pip`).
- **Diagnóstico automático (`preflight.py`)**: detecta sistema operativo, estado de `adb` (con descarga oficial automática desde Google), drivers USB faltantes en Windows, integridad del APK embebido y telemetría en vivo del Infinix conectado.
- **Ventana dedicada**:
  - **macOS**: binario nativo en Objective-C ([`MatrixHost.m`](installer/macos/MatrixHost.m)) con `NSWindow` oscura + `WKWebView`.
  - **Windows / Linux**: modo ventana app en Edge/Chrome/Chromium/Brave con fallback automático a `--cli`.
- **Prueba visual en los 288 LEDs**: tras instalar y conceder permisos, enciende un `✓` directamente en la matriz trasera del teléfono para confirmar la conexión física.

---

## Estructura del proyecto

```text
MatrixOS/
├── app/                         # Aplicación Android (Kotlin + Jetpack Compose + Material 3)
│   └── src/main/
│       ├── aidl/                # IMatrixLedService.aidl (Shizuku)
│       └── java/com/matrixos/note60/
│           ├── engine/          # Motor 20x15, canvas, tipografía e iconos pixel
│           ├── hardware/        # MatrixAdbDaemon, TranLedBinderTransport, MatrixSpec
│           ├── media/           # Decodificador GIF y conversor multimedia
│           ├── modules/         # AOD, carga, notificaciones, audio, arcade, webhook
│           ├── service/         # ForegroundService, NotificationListener, BootReceiver
│           └── ui/              # Pantallas Compose y simulador 288 LEDs
└── installer/                   # Instalador de escritorio sin dependencias
    ├── build_installer.py       # Compila APK, host macOS y genera dist/
    ├── macos/MatrixHost.m       # Host nativo Cocoa + WKWebView
    └── src/                     # web_app.py, preflight.py, adb_manager.py, matrix_workflow.py, cli_app.py
```

---

## Compilar desde fuentes

1. **Requisitos:** Android SDK (`compileSdk = 36`), JDK 17+, Python 3.9+ (y Xcode Command Line Tools / `clang` si compilas el bundle en macOS).
2. **Compilar el APK:**
   ```bash
   ./gradlew assembleDebug
   ```
3. **Generar instaladores y paquete universal (`dist/`):**
   ```bash
   python3 installer/build_installer.py
   ```
   Generará en `dist/`:
   - `MatrixOS_Instalador_Universal.zip`
   - `MatrixOS Instalador.app`
   - `MatrixOS_Instalador.pyz`
   - `Abrir_en_Windows.bat`
   - `Abrir_en_Linux.sh`
   - `LEEME.txt`

---

## Compatibilidad

Diseñado específicamente para **Infinix NOTE 60 Pro (`X6878`)** con Active Matrix Display trasero (`20×15` / `288` LEDs).
