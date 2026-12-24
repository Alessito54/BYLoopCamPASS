# Compatibilidad y arquitectura: cámara virtual en Cuttlefish (Mac M5)

Fecha: 2026-12-22. Cubre las fases 1 y 3 (auditoría) y propone el plan para las siguientes.

Niveles de evidencia usados aquí:

- **Probado**: ejecutado sobre la imagen Android exacta que instala cuttlefish-mac.
- **Leído**: visto en el código o en el binario, sin ejecutarlo.
- **Pendiente**: sin verificar.

La prueba se hizo en Linux con QEMU 8.2.2 en emulación pura (TCG), sin HVF. Sirve para comprobar comportamiento de Android, no rendimiento ni el arranque en la Mac.

## 0. Actualización: bloqueo resuelto

Las secciones 1 a 9 son la auditoría inicial, anterior a esta solución. Las pruebas de abajo se hicieron en Linux con emulación pura, salvo la de FPS.

| Bloqueo en `virtual_camera` | Solución |
|---|---|
| Exige `GL_EXT_YUV_target` | `libvcamyuv.so` dibuja en RGBA y convierte a YUV por CPU |
| Pide búferes YUV renderizables por GPU, que minigbm no asigna | La misma biblioteca retira ese bit de la petición |
| SELinux impide a SwiftShader generar código (`execmem`) | Una regla para `virtual_camera`, igual que la que ya tiene `surfaceflinger` |

| Prueba | Resultado |
|---|---|
| Registrar y listar la cámara (Camera2) | Correcto; `cameraserver` también la expone a Camera1 |
| Fotogramas YUV 1280x720 | Colores, orientación y contador correctos, también tras el bucle |
| Captura JPEG 1280x720 | Correcta |
| App Cámara de Android sin modificar | Muestra el vídeo con su proporción correcta |
| Cerrar la app | El broker libera el stream |
| Reinicio de Android | La corrección permanece, SELinux en Enforcing |
| Desinstalación | Archivos originales restaurados |
| Velocidad en MacBook Air M5, 1280x720 | 29,4 FPS en 600 fotogramas (versión sin panel) |
| Camera1, cámaras 0 y 1 | Vista previa y JPEG correctos |
| Camera2, cámaras 0 y 1 | Vista previa y JPEG correctos |
| Facebook en la Mac, cámara trasera | Abre la cámara y recibe 1280x720 |
| Facebook con la frontal, WhatsApp | Pendiente |
| CameraX | Pendiente |

### Identificadores de cámara

Con los nombres del servicio (`v0_1000`, `v0_1001`), Facebook abría la cámara y no llegaba a configurar ningún stream; mostraba «Unable to open the camera». Desde que `libvcamyuv.so` los publica como `0` y `1`, recibe imagen. La traducción se hace en las cadenas que el servicio lee y escribe por Binder.

Diferencias con el plan que sigue: no hizo falta compilar AOSP, el cambio se instala con `adb remount` y persiste, y sí hay una regla SELinux nueva.

## 1. Diagnóstico

| Punto | Resultado | Evidencia |
|---|---|---|
| Imagen | Android 16, API 36.1, `BP4A.251205.006`, build `14781626`, `userdebug`, solo arm64-v8a | Probado |
| Integridad | SHA-256 coincide con el fijado por el proyecto | Probado |
| Arranque de la imagen y ADB | Correctos, SELinux en Enforcing | Probado (TCG) |
| Servicio oficial `virtual_camera` | Viene en la imagen y arranca a demanda | Probado |
| Registrar una cámara con ese servicio | **Falla**: `GL_EXT_YUV_target not supported`, código 95 | Probado |
| Causa | El SwiftShader de la imagen no incluye `VK_ANDROID_external_format_resolve`; ANGLE lo necesita para ofrecer esa extensión | Leído |
| Sustituir el binario del servicio sin reconstruir la imagen | Funciona en Enforcing, desde un tmpfs con la etiqueta correcta | Probado |
| Cámaras existentes | HAL emulado de Google con 3 cámaras (0, 1 y 2); 2 visibles para Camera1 | Probado |
| cuttlefish-mac en M5 base con macOS 27.0.1 | El autor probó M1 (27.0) y M5 Pro (27.2). Esa combinación exacta no aparece | Pendiente |
| Estado de tu Mac (disco, Homebrew, Python, HVF) | Se obtiene con `audit-mac.sh` | Pendiente |

## 2. Alternativas

| Opción | Estado en esta imagen | Trabajo necesario | Decisión |
|---|---|---|---|
| **A. `virtual_camera` de AOSP** | Presente, bloqueado por una extensión GL | Parchear su conversión RGBA a YUV y sustituir un binario | **Elegida** |
| B. V4L2 | `v4l2loopback` cargado y `/dev/video0` presente, pero ningún HAL de la imagen lo lee | Compilar el HAL de cámara externa y declararlo en VINTF | Reserva |
| C. `jsuppe/aosp-virtual-camera` | No está integrado; soporta Android 13 y Android 17 (Pi 5) | Modificar SystemServer, JNI, SELinux y VINTF, y compilar la imagen completa | Descartada |

Android 17 no es necesario: el bloqueo está en el render por software, no en la versión de Android.

## 3. Matriz de `aosp-virtual-camera`

| Componente | Versión original | Android 16 | Adaptación necesaria |
|---|---|---|---|
| AIDL | Interfaz propia `android.hardware.virtualcamera.hal` V6 | No existe en la imagen | Compilarla e instalarla en ambos lados |
| HAL | APEX de vendor, adaptador camera provider/device V1 | Sin destino Android 16 | Portar y validar; el adaptador V2 está en el repo, pero la ruta de A13 usa V1 |
| Service | Dentro de `system_server` | Requiere cambiar SystemServer | Recompilar framework |
| VINTF | Fragmentos distintos para A13 y A17 | Sin variante A16 | Crear y validar |
| SELinux | Políticas de A13 y A17 | Sin variante A16 | Crear y validar |
| Producer API | `registerCamera()` devuelve una Surface por callback | El nombre Binder `virtual_camera` ya lo ocupa el servicio oficial | Renombrar, como ya hace su integración de A17 |

## 4. Arquitectura definitiva

```text
MP4 (Storage Access Framework)
  -> VirtualCameraProducer (app Kotlin)
       MediaExtractor -> MediaCodec -> FrameRenderer (GLES)
  -> Surface que entrega el servicio
  -> virtual_camera (binario oficial con parche YUV por CPU)
  -> cameraserver -> Camera2 / CameraX / Camera1 -> apps

Registro:
  VirtualCameraProducer <-Binder-> broker (app_process, UID shell)
                                     -> IVirtualCameraService.registerCamera(deviceId = 0)
```

### Por qué hace falta el broker

- `CREATE_VIRTUAL_DEVICE` es `internal|role`: una app normal no puede obtenerlo, ni firmada con la clave de plataforma. El UID shell sí lo tiene concedido (probado).
- La API Java oficial (VirtualDeviceManager) asocia la cámara a un dispositivo virtual, y las apps normales no la verían. El servicio nativo acepta `deviceId = 0`, el dispositivo principal (leído).
- El broker se inicia por ADB, sin root. Root solo hace falta para sustituir el binario.

### API real del productor

Interfaz `android.companion.virtualcamera`:

- `registerCamera(token, configuration, deviceId)`, `unregisterCamera(token)`, `getCameraId(token)`
- Callback: `onStreamConfigured(streamId, surface, width, height, pixelFormat)`, `onProcessCaptureRequest(streamId, frameId)`, `onStreamClosed(streamId)`
- Entrada: RGBA_8888 o YUV_420_888, hasta 60 FPS. Salida: YUV, JPEG e IMPLEMENTATION_DEFINED.

## 5. Dependencias

- Mac: Homebrew, Xcode CLT, Python 3.12 o posterior, 16 GiB libres; `adb`, `scrcpy` y `lz4`.
- Apps: Android SDK 36 y un JDK.
- Binario parcheado: fuentes de `frameworks/av/services/camera/virtualcamera` de la versión que corresponde a `BP4A.251205.006`.

## 6. Cambios necesarios

1. En `virtual_camera`: quitar la exigencia de `GL_EXT_YUV_target`, renderizar a RGBA y convertir a YUV por CPU.
2. Script que coloca el binario en un tmpfs y lo monta sobre `/system/bin/virtual_camera`. Se repite en cada arranque.
3. Broker, app productora y las tres apps de prueba.
4. Opcional: desactivar el HAL emulado para que la cámara virtual sea la única.

No se tocan VINTF, SELinux, SystemServer ni la imagen.

## 7. Riesgos

| Riesgo | Efecto | Mitigación |
|---|---|---|
| 720p a 30 FPS sin GPU: decodificación, GLES y conversión van por CPU | Puede no alcanzar 30 FPS | Medir pronto con 640x480 y 1280x720 antes de hacer la interfaz |
| Compilar un módulo de AOSP | Dependencias de libgui y libbinder | Primero, compilar solo el módulo contra las bibliotecas de la imagen; si falla, usar una máquina Linux con AOSP |
| Las apps abren la cámara 0 o 1 por defecto | Verían la cámara emulada | Desactivar el HAL emulado o registrar la virtual como trasera |
| El hardware se declara `EXTERNAL`, sin flash ni 3A real | Algunas apps pueden rechazarla | Documentarlo en las pruebas |
| Todos los streams de una sesión deben tener la misma proporción | Fallan apps que mezclan 4:3 y 16:9 | Probar con CameraX y documentar |
| La imagen no incluye Google Play | No funcionarán apps que dependan de sus servicios | Instalar APK que no los necesiten |

## 8. Plan de compilación y puertas de validación

| Etapa | Dónde | Se da por superada cuando |
|---|---|---|
| 1. Instalar cuttlefish-mac | Mac | Android arranca, ADB responde y sigue estable |
| 2. Compilar `virtual_camera` parcheado | Linux | `enable_test_camera` registra la cámara |
| 3. Capturar con Camera2Test | Linux y Mac | La app abre la cámara y recibe fotogramas YUV y JPEG con el contenido correcto |
| 4. Broker y prototipo con MP4 | Mac | El vídeo se ve en Camera2Test; FPS medidos |
| 5. App VirtualCameraProducer completa | Mac | Play, Pause, Stop, Loop y cambio de vídeo pasan |
| 6. CameraX, Camera1 y apps de terceros | Mac | Tabla de compatibilidad con resultados reales |

## 9. Comandos verificados contra el código de cuttlefish-mac

Todas las opciones de tu comando `setup` existen. Hay dos ajustes:

- `--prebuilt-qemu` instala QEMU ya compilado, como alternativa a `--build-qemu`.
- El ADB del dispositivo está en `127.0.0.1:16523`. Si hay más dispositivos conectados, usa `adb -s 127.0.0.1:16523`.

```bash
git clone https://github.com/zhaoawd/cuttlefish-mac.git
cd cuttlefish-mac
python3 -B cfctl.py setup --check-only
python3 -B cfctl.py setup --install-deps --build-qemu --download-image \
  --name my-phone --install-app --strict
python3 -B cfctl.py --device my-phone device start
```

Prueba que reproduce el bloqueo:

```bash
adb -s 127.0.0.1:16523 shell cmd -w virtual_camera enable_test_camera
adb -s 127.0.0.1:16523 logcat -d -s VirtualCameraService
```

## Fuentes

- https://github.com/zhaoawd/cuttlefish-mac (commit `1aa1ea1`)
- https://github.com/jsuppe/aosp-virtual-camera (commit `276d27c`)
- `virtualcamera` y SELinux de Android 16, leídos en los repositorios de LineageOS 23.0, porque android.googlesource.com no era accesible. Las cadenas clave se confirmaron en el binario de la imagen.
- `frameworks/base`, rama `android16-release`, en github.com/aosp-mirror
