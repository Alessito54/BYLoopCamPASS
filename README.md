# BYLoopCamPASS

Convierte un MP4 en una cámara de Android. Funciona en un teléfono virtual Cuttlefish sobre Mac con Apple Silicon, y las apps lo ven como una cámara del sistema a través de Camera2 y Camera1, sin modificar sus APK.

Pensado para desarrollar y probar apps de cámara con una entrada de vídeo repetible.

## Qué hace

- Reproduce el vídeo a 1280×720, con pausa, bucle y punto de inicio configurable.
- Ajusta la imagen: llenar, vídeo completo, girar y espejo.
- Se presenta como cámara trasera (`0`) y frontal (`1`), las dos con el mismo vídeo.
- Da al teléfono el internet de la Mac e instala APK desde el panel, incluida Aurora Store.
- Se controla desde un panel local en el navegador.
- Enciende el teléfono, conecta la cámara y abre el panel con un doble clic.

## Requisitos

- Mac con Apple Silicon. Probado en un MacBook Air M5 con macOS 27.0.1.
- [cuttlefish-mac](https://github.com/zhaoawd/cuttlefish-mac) con la imagen Android 16 `14781626` y un dispositivo llamado `my-phone`.
- Python 3.12 o posterior, `adb` y `scrcpy`.

## Instalación

```bash
mkdir -p ~/virtual-android-camera/emulator
cd ~/virtual-android-camera/emulator
git clone https://github.com/zhaoawd/cuttlefish-mac.git
cd cuttlefish-mac
python3 -B cfctl.py setup --install-deps --build-qemu --download-image --name my-phone --install-app --strict

cd ~/virtual-android-camera
git clone https://github.com/Alessito54/BYLoopCamPASS.git camara-virtual
cp "camara-virtual/Camara Virtual.command" ~/Desktop/
```

Después, doble clic en `Camara Virtual`. La primera vez instala la corrección y reinicia Android.

El segundo dispositivo de cuttlefish-mac usa el puerto ADB 16523, el valor por defecto aquí. Si el tuyo es otro, define `CF_SERIAL`, por ejemplo `CF_SERIAL=127.0.0.1:16525`.

## Cómo funciona

```text
MP4 -> MediaExtractor -> MediaCodec -> FrameRenderer (GLES)
    -> servicio virtual_camera de Android -> cameraserver -> Camera2 / Camera1 -> apps

Panel (navegador) -> panel.py (127.0.0.1) -> ADB -> Broker (UID shell)
```

Android 16 ya incluye el servicio `virtual_camera`, pero en esta imagen fallaba por los tres primeros motivos. El cuarto afecta a algunas apps:

| Bloqueo | Solución |
|---|---|
| Exige `GL_EXT_YUV_target`, que SwiftShader no ofrece | `libvcamyuv.so` dibuja en RGBA y convierte a YUV por CPU |
| Pide búferes YUV renderizables por GPU | La misma biblioteca retira ese bit de la petición |
| SELinux impide a SwiftShader generar código | Una regla `execmem` solo para `virtual_camera` |
| Llama a sus cámaras `v0_1000`, y algunas apps esperan números | La biblioteca publica `0` y `1`; el HAL emulado, que usa esos nombres, se detiene mientras tanto |

SELinux sigue en modo Enforcing y no hace falta compilar AOSP.

## Estructura

| Ruta | Contenido |
|---|---|
| `Camara Virtual.command` | Lanzador de doble clic |
| `panel/` | Servidor local y página de control |
| `vcam.sh` | Instalar, probar, detener y desinstalar |
| `src/broker/` | Registro de la cámara, reproducción, decodificación y dibujo |
| `src/vcam_yuv_shim.c` | Corrección del servicio de Android |
| `src/probe/` | App de prueba Camera2 |
| `files/` | Componentes ya compilados |
| `docs/compatibilidad.md` | Auditoría y resultados de las pruebas |

Para recompilar, consulta `src/build.sh` (Linux).

## Comandos

```bash
bash vcam.sh install      # instala la corrección
bash vcam.sh test         # mide FPS y guarda una foto, con el panel abierto
bash vcam.sh stop         # retira la cámara
bash vcam.sh uninstall    # restaura los archivos originales
```

## Limitaciones

- Solo funciona con el build `14781626`; el instalador lo comprueba.
- Todo se dibuja por CPU. La versión inicial midió 29,4 FPS a 720p; el panel actual añade un paso de dibujo que aún no se ha medido.
- CameraX está sin probar.
- Solo ofrece tamaños 16:9 (640×360, 1024×576 y 1280×720), y todas las salidas de una sesión deben tener la misma proporción.
- No tiene flash ni enfoque, aunque la imagen de Android los anuncia.
- La imagen no incluye Google Play.

## Licencias

`files/virtual_camera` es de Android Open Source Project, con Apache License 2.0. Ver `NOTICE`.
