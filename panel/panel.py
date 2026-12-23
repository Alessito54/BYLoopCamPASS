#!/usr/bin/env python3
"""Panel de la cámara virtual: enciende el teléfono, conecta la cámara y sirve la página local.

Solo escucha en 127.0.0.1 y exige una clave que se genera en cada arranque.
"""
import hmac
import json
import mimetypes
import os
import re
import secrets
import shutil
import socket
import subprocess
import sys
import threading
import time
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, unquote, urlparse

HERE = Path(__file__).resolve().parent
KIT = HERE.parent
DATA = Path(os.environ.get("VCAM_DATA", KIT.parent / "camara-datos"))
VIDEOS = DATA / "videos"
STATE_FILE = DATA / "estado.json"
RUN_FILE = DATA / "panel.json"
LOG_FILE = DATA / "panel.log"
CF_DIR = Path(os.environ.get("CF_DIR", KIT.parent / "emulator" / "cuttlefish-mac"))
NAME = os.environ.get("CF_NAME", "my-phone")
SERIAL = os.environ.get("CF_SERIAL", "127.0.0.1:16523")
PORT = int(os.environ.get("VCAM_PORT", "47815"))
TMP = "/data/local/tmp"
CAMERA_HAL = "vendor.camera-provider-2-7-google"
ADB = ["adb", "-H", "127.0.0.1", "-P", "5037"]
MAX_VIDEO = 4 * 1024 ** 3
DEFAULTS = {"video": "", "start": 0, "loop": True, "fit": "fill", "rotation": 0,
            "mirror": False, "facing": "back"}

os.environ["PATH"] = "/opt/homebrew/bin:/usr/local/bin:" + os.environ.get("PATH", "")
for _key in ("ADB_SERVER_SOCKET", "ANDROID_ADB_SERVER_ADDRESS", "ANDROID_ADB_SERVER_PORT"):
    os.environ.pop(_key, None)


class Failure(Exception):
    """Error que se muestra tal cual en el panel."""


def log(text):
    print(time.strftime("%H:%M:%S"), text, flush=True)


def run(args, timeout=30, check=True, env=None, cwd=None):
    try:
        p = subprocess.run(args, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                           stderr=subprocess.STDOUT, timeout=timeout, env=env, cwd=cwd)
    except subprocess.TimeoutExpired:
        raise Failure(f"{Path(str(args[0])).name} tardó demasiado en responder")
    except FileNotFoundError:
        raise Failure(f"No encuentro el programa {args[0]}")
    text = p.stdout.decode(errors="replace").replace("\r", "").strip()
    if check and p.returncode:
        log(f"fallo ({p.returncode}): {' '.join(map(str, args))}\n{text}")
        raise Failure(text.splitlines()[-1] if text else f"{args[0]} terminó con error")
    return text


def adb(*args, **kwargs):
    return run([*ADB, "-s", SERIAL, *args], **kwargs)


def booted():
    state = adb("get-state", check=False, timeout=10)
    if state != "device":
        if "daemon" in state or "refused" in state:
            run(["adb", "start-server"], check=False)
        elif "offline" in state:
            run([*ADB, "disconnect", SERIAL], check=False)
        run([*ADB, "connect", SERIAL], check=False, timeout=10)
    return adb("shell", "getprop sys.boot_completed", check=False, timeout=15) == "1"


class Camera:
    def __init__(self):
        self.lock = threading.RLock()  # Una operación a la vez sobre el teléfono.
        self.settings = dict(DEFAULTS)
        try:
            saved = json.loads(STATE_FILE.read_text())
            self.settings.update({k: saved[k] for k in DEFAULTS if k in saved})
        except (OSError, ValueError):
            pass
        self.phase = "starting"  # starting | ready | error | off
        self.step = "Preparando"
        self.error = ""
        self.port = 0
        self.scrcpy = None
        self.last = {}

    def save(self):
        temp = STATE_FILE.with_suffix(".tmp")
        temp.write_text(json.dumps(self.settings, ensure_ascii=False, indent=1))
        temp.replace(STATE_FILE)

    # ---- Encendido ----

    def launch(self):
        with self.lock:
            self.phase, self.error = "starting", ""
            try:
                self.step = "Encendiendo el teléfono"
                self.power_on()
                self.step = "Comprobando la cámara virtual"
                self.ensure_installed()
                self.step = "Conectando la cámara"
                self.connect_camera()
                self.step = "Abriendo la ventana del teléfono"
                note = ""
                try:
                    self.open_phone()
                except Failure as e:
                    note = str(e)
                self.phase, self.step, self.error = "ready", "", note
                log("listo")
            except Exception as e:  # Cualquier fallo debe verse en el panel.
                log(f"error en '{self.step}': {e!r}")
                self.phase, self.error = "error", str(e) or repr(e)

    def cfctl(self, *args, timeout=300):
        script = CF_DIR / "cfctl.py"
        if not script.is_file():
            raise Failure(f"No encuentro cuttlefish-mac en {CF_DIR}")
        return run([sys.executable, "-B", str(script), "--device", NAME, "device", *args],
                   timeout=timeout, cwd=str(CF_DIR))

    def power_on(self):
        if not booted():
            try:
                # Sin la ventana de QEMU, que es la que esconde el ratón.
                self.cfctl("start", "--app-windows")
            except Failure as e:
                log(f"inicio sin ventana no disponible: {e}")
                self.cfctl("start")
        for _ in range(60):
            if booted():
                return
            time.sleep(2)
        raise Failure("Android no terminó de arrancar")

    def ensure_installed(self):
        ok = adb("shell", "[ -f /system/lib64/libvcamyuv.so ] && grep -q 'allow virtual_camera "
                 "self (process (execmem' /system_ext/etc/selinux/system_ext_sepolicy.cil && echo si",
                 check=False)
        if ok != "si":
            self.step = "Instalando la cámara virtual (solo la primera vez)"
            run(["bash", str(KIT / "vcam.sh"), "install"], timeout=1800,
                env=dict(os.environ, CF_SERIAL=SERIAL, CF_NAME=NAME, CF_DIR=str(CF_DIR)))

    # ---- Cámara ----

    def connect_camera(self):
        files = KIT / "files"
        # virtual_camera conserva cámaras cuyo dueño murió: reiniciarlo es lo que las retira.
        adb("shell", f"[ -f {TMP}/broker.pid ] && kill $(cat {TMP}/broker.pid) 2>/dev/null; "
            f"rm -f {TMP}/broker.pid; su 0 setprop ctl.stop virtual_camera; "
            f"su 0 setprop ctl.stop {CAMERA_HAL}; sleep 1", check=False)
        adb("push", str(files / "broker.jar"), f"{TMP}/broker.jar")
        adb("push", str(files / "run-broker.sh"), f"{TMP}/run-broker.sh")
        out = adb("shell", f"sh {TMP}/run-broker.sh {self.settings['facing']}", timeout=150)
        if not out.startswith("REGISTERED"):
            raise Failure("La cámara no se pudo registrar: " + (out.splitlines() or ["sin respuesta"])[-1])
        log(out)
        self.port = int(adb("forward", "tcp:0", "localabstract:vcam_broker"))
        s = self.settings
        for order in (f"LOOP {int(s['loop'])}", f"FIT {s['fit']}", f"ROTATE {s['rotation']}",
                      f"MIRROR {int(s['mirror'])}"):
            self.order(order)
        if s["video"] and (VIDEOS / s["video"]).is_file():
            self.load(s["video"], s["start"])

    def order(self, line):
        if not self.port:
            raise Failure("La cámara no está conectada")
        try:
            with socket.create_connection(("127.0.0.1", self.port), timeout=10) as c:
                c.sendall((line + "\n").encode())
                with c.makefile("r", encoding="utf-8") as reply:
                    text = reply.readline()
            self.last = json.loads(text)
        except (OSError, ValueError):
            raise Failure("Se perdió la conexión con la cámara. Pulsa Reconectar.")
        return self.last

    def load(self, name, start=0):
        path = VIDEOS / name
        remote = f"{TMP}/vcam-{secrets.token_hex(4)}{path.suffix.lower()}"
        adb("push", str(path), remote, timeout=600)
        adb("shell", f"chmod 644 {remote}")
        status = self.order(f"LOAD {remote}")
        if status["error"]:
            adb("shell", f"rm -f {remote}", check=False)
            raise Failure("Android no puede abrir este video: " + status["error"])
        # El reproductor ya usa el nuevo: los anteriores sobran.
        adb("shell", f"for f in {TMP}/vcam-*; do [ $f = {remote} ] || rm -f $f; done", check=False)
        if start:
            self.order(f"START {int(start)}")
        self.order("PLAY")
        self.settings.update(video=name, start=int(start))
        self.save()

    # ---- Ventana del teléfono ----

    def open_phone(self):
        binary = shutil.which("scrcpy")
        if not binary:
            raise Failure("Falta scrcpy para mostrar el teléfono")
        if self.scrcpy and self.scrcpy.poll() is None:
            self.scrcpy.terminate()
            try:
                self.scrcpy.wait(5)
            except subprocess.TimeoutExpired:
                self.scrcpy.kill()
        adb("shell", "input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard", check=False)
        with LOG_FILE.open("ab") as out:
            self.scrcpy = subprocess.Popen(
                [binary, "-s", SERIAL, "--no-audio", "--stay-awake", "--max-size=1024",
                 "--max-fps=30", "--window-title=Teléfono Android"],
                stdin=subprocess.DEVNULL, stdout=out, stderr=out, start_new_session=True)
        time.sleep(2)
        if self.scrcpy.poll() is not None:
            raise Failure("La ventana del teléfono no se pudo abrir (detalles en panel.log)")

    def open_app(self):
        adb("shell", "input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard; "
            "for p in CAMERA RECORD_AUDIO ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION; do "
            "pm grant com.android.camera2 android.permission.$p; done; "
            "am start -n com.android.camera2/com.android.camera.CameraActivity")

    def power_off(self):
        self.step = "Apagando el teléfono"
        if self.scrcpy and self.scrcpy.poll() is None:
            self.scrcpy.terminate()
        self.cfctl("stop")
        self.phase, self.step, self.port = "off", "", 0

    # ---- Órdenes de la página ----

    def act(self, action, value):
        if action == "retry":
            if self.phase == "starting":
                return
            self.phase = "starting"
            threading.Thread(target=self.launch, daemon=True).start()
            return
        if self.phase != "ready":
            raise Failure("El teléfono todavía no está listo")
        with self.lock:
            s = self.settings
            if action in ("play", "pause", "stop"):
                self.order(action.upper())
            elif action == "seek":
                self.order(f"SEEK {max(0, int(value))}")
            elif action == "start":
                s["start"] = self.order(f"START {max(0, int(value))}")["start"]
            elif action == "loop":
                s["loop"] = bool(value)
                self.order(f"LOOP {int(s['loop'])}")
            elif action == "mirror":
                s["mirror"] = bool(value)
                self.order(f"MIRROR {int(s['mirror'])}")
            elif action == "rotation" and value in (0, 90, 180, 270):
                s["rotation"] = value
                self.order(f"ROTATE {value}")
            elif action == "fit" and value in ("fill", "fit", "stretch"):
                s["fit"] = value
                self.order(f"FIT {value}")
            elif action == "facing" and value in ("front", "back"):
                s["facing"] = value
                self.connect_camera()
            elif action == "load":
                name = clean(value)
                if not (VIDEOS / name).is_file():
                    raise Failure("Ese video ya no está")
                self.load(name)
            elif action == "phone":
                self.open_phone()
            elif action == "app":
                self.open_app()
            elif action == "off":
                self.power_off()
                threading.Timer(2, lambda: os._exit(0)).start()
            else:
                raise Failure("Orden desconocida")
            self.save()

    def snapshot(self):
        player = {}
        if self.phase == "ready":
            if self.lock.acquire(blocking=False):  # Si hay otra operación, sirve el último dato.
                try:
                    player = self.order("STATUS")
                except Failure as e:
                    return self.view({}, str(e))
                finally:
                    self.lock.release()
            else:
                player = self.last
        return self.view(player, self.error)

    def view(self, player, error):
        videos = sorted((p for p in VIDEOS.iterdir() if p.is_file() and p.suffix != ".part"),
                        key=lambda p: -p.stat().st_mtime)
        return {"phase": self.phase, "step": self.step, "error": error, "player": player,
                "settings": self.settings, "videos": [p.name for p in videos]}


def clean(name):
    """Nombre de archivo simple y seguro; conserva letras acentuadas."""
    base = Path(str(name).replace("\\", "/")).name
    base = re.sub(r"[^\w .()-]", "_", base).strip(" .")[-120:]
    if not base or Path(base).suffix.lower() not in (".mp4", ".m4v", ".mov", ".webm", ".mkv", ".3gp"):
        raise Failure("Usa un video MP4, MOV, M4V, WebM, MKV o 3GP")
    return base


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    camera = None
    token = ""

    def log_message(self, *args):
        pass

    def reply(self, code, body, kind="application/json; charset=utf-8"):
        if not isinstance(body, bytes):
            body = json.dumps(body, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.end_headers()
        self.wfile.write(body)

    def allowed(self, query):
        # Frena a otras páginas web abiertas en el navegador (CSRF y DNS rebinding).
        if self.headers.get("Host") != f"127.0.0.1:{PORT}":
            return False
        given = self.headers.get("X-Token") or query.get("t", [""])[0]
        return hmac.compare_digest(given.encode(), self.token.encode())

    def do_GET(self):
        url = urlparse(self.path)
        query = parse_qs(url.query)
        if url.path == "/":
            return self.reply(200, (HERE / "index.html").read_bytes(), "text/html; charset=utf-8")
        if not self.allowed(query):
            return self.reply(403, {"error": "Abre el panel desde el icono Camara Virtual"})
        if url.path == "/api/status":
            return self.reply(200, self.camera.snapshot())
        if url.path.startswith("/video/"):
            return self.video(unquote(url.path[7:]))
        return self.reply(404, {"error": "No existe"})

    def video(self, name):
        try:
            path = VIDEOS / clean(name)
            size = path.stat().st_size
        except (Failure, OSError):
            return self.reply(404, {"error": "No existe"})
        first, last = 0, size - 1
        match = re.fullmatch(r"bytes=(\d*)-(\d*)", self.headers.get("Range", ""))
        if match and (match[1] or match[2]):
            if match[1]:
                first = int(match[1])
                last = min(int(match[2]) if match[2] else last, last)
            else:
                first = max(0, size - int(match[2]))
            if first > last:
                return self.reply(416, {"error": "Rango no válido"})
        self.send_response(206 if match else 200)
        self.send_header("Content-Type", mimetypes.guess_type(path.name)[0] or "video/mp4")
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(last - first + 1))
        if match:
            self.send_header("Content-Range", f"bytes {first}-{last}/{size}")
        self.end_headers()
        try:
            with path.open("rb") as f:
                f.seek(first)
                left = last - first + 1
                while left > 0:
                    chunk = f.read(min(1 << 18, left))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    left -= len(chunk)
        except (BrokenPipeError, ConnectionResetError):
            self.close_connection = True

    def do_POST(self):
        url = urlparse(self.path)
        length = int(self.headers.get("Content-Length") or 0)
        if not self.allowed({}):
            self.close_connection = True
            return self.reply(403, {"error": "Abre el panel desde el icono Camara Virtual"})
        try:
            if url.path == "/api/upload":
                return self.reply(200, {"name": self.upload(length)})
            if url.path == "/api/action" and length < 10000:
                order = json.loads(self.rfile.read(length))
                self.camera.act(order.get("action"), order.get("value"))
                return self.reply(200, self.camera.snapshot())
            self.close_connection = True
            return self.reply(404, {"error": "No existe"})
        except (Failure, ValueError, TypeError, OSError) as e:
            self.close_connection = True
            return self.reply(400, {"error": str(e)})

    def upload(self, length):
        name = clean(unquote(self.headers.get("X-Name", "")))
        if not 0 < length <= MAX_VIDEO:
            raise Failure("El video está vacío o supera 4 GB")
        if shutil.disk_usage(VIDEOS).free < length + 2 * 1024 ** 3:
            raise Failure("No hay espacio suficiente en la Mac")
        temp = VIDEOS / f"{secrets.token_hex(6)}.part"
        try:
            with temp.open("wb") as f:
                left = length
                while left:
                    chunk = self.rfile.read(min(1 << 20, left))
                    if not chunk:
                        raise Failure("La copia del video se interrumpió")
                    f.write(chunk)
                    left -= len(chunk)
            temp.replace(VIDEOS / name)
        finally:
            temp.unlink(missing_ok=True)
        return name


def show(token):
    url = f"http://127.0.0.1:{PORT}/#{token}"
    if os.environ.get("VCAM_NO_BROWSER"):
        print(url, flush=True)
    else:
        webbrowser.open(url)


def running():
    """Clave del panel que ya está abierto, si responde."""
    try:
        token = json.loads(RUN_FILE.read_text())["token"]
        with socket.create_connection(("127.0.0.1", PORT), timeout=2) as c:
            c.sendall(f"GET /api/status HTTP/1.1\r\nHost: 127.0.0.1:{PORT}\r\nX-Token: {token}\r\n"
                      "Connection: close\r\n\r\n".encode())
            answer = b""
            while chunk := c.recv(65536):
                answer += chunk
            return token if b" 200 " in answer[:64] else None
    except (OSError, ValueError, KeyError):
        return None


def serve():
    token = secrets.token_urlsafe(24)
    Handler.camera, Handler.token = Camera(), token
    server = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
    server.daemon_threads = True
    RUN_FILE.touch(mode=0o600)
    RUN_FILE.write_text(json.dumps({"token": token, "pid": os.getpid()}))
    for leftover in VIDEOS.glob("*.part"):
        leftover.unlink()
    threading.Thread(target=Handler.camera.launch, daemon=True).start()
    server.serve_forever()


def main():
    VIDEOS.mkdir(parents=True, exist_ok=True)
    if "--serve" in sys.argv:
        return serve()
    token = running()
    if not token:
        RUN_FILE.unlink(missing_ok=True)
        with LOG_FILE.open("ab") as out:  # Sobrevive al cierre de la Terminal.
            subprocess.Popen([sys.executable, "-B", str(Path(__file__).resolve()), "--serve"],
                             stdin=subprocess.DEVNULL, stdout=out, stderr=out, start_new_session=True)
        for _ in range(40):
            time.sleep(0.25)
            token = running()
            if token:
                break
        else:
            sys.exit(f"El panel no pudo arrancar. Revisa {LOG_FILE}")
    show(token)


if __name__ == "__main__":
    main()
