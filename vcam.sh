#!/bin/bash
# Camara virtual para my-phone (cuttlefish-mac, imagen Android 14781626).
#   bash vcam.sh install            instala la correccion y reinicia Android
#   bash vcam.sh test               captura con Camera2, mide FPS y guarda una foto
#   bash vcam.sh stop               retira la camara virtual
#   bash vcam.sh uninstall          restaura los archivos originales
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
NAME="${CF_NAME:-my-phone}"
SERIAL="${CF_SERIAL:-127.0.0.1:16523}"
CF_DIR="${CF_DIR:-$HOME/virtual-android-camera/emulator/cuttlefish-mac}"
WAIT="${VCAM_WAIT:-30}"
BUILD=14781626
ORIGINAL=627759f2956ea4477bc42efbc76edf43831c634c987cc4d6b2222d5fbae2fd47
TMP=/data/local/tmp
CAMERA_HAL=vendor.camera-provider-2-7-google

die() { echo "ERROR: $*" >&2; exit 1; }
# Same ADB server and environment as cfctl.py.
unset ADB_SERVER_SOCKET ANDROID_ADB_SERVER_ADDRESS ANDROID_ADB_SERVER_PORT
ADB=(adb -H 127.0.0.1 -P 5037)
a() { "${ADB[@]}" -s "$SERIAL" "$@"; }

# Reconnects only when the link is not healthy.
relink() {
  local state
  state="$(a get-state 2>&1 | tr -d '\r' || true)"
  case "$state" in
    device) return 0 ;;
    *"cannot connect to daemon"*|*"onnection refused"*) adb start-server >/dev/null 2>&1 || true ;;
    *offline*) "${ADB[@]}" disconnect "$SERIAL" >/dev/null 2>&1 || true ;;
  esac
  "${ADB[@]}" connect "$SERIAL" >/dev/null 2>&1 || true
}

no_answer() {
  {
    echo "--- diagnostico ---"
    echo "adb: $(command -v adb)"; adb version 2>&1 | head -3
    echo "dispositivos:"; "${ADB[@]}" devices -l 2>&1
    echo "conectar: $("${ADB[@]}" connect "$SERIAL" 2>&1)"
    echo "estado: $(a get-state 2>&1)"
    echo "arranque: [$(a shell getprop sys.boot_completed 2>&1)]"
    echo "-------------------"
  } >&2
  die "Android no responde en $SERIAL. Copia el diagnostico."
}

restart() {
  echo "Reiniciando Android..."
  if [ -n "${RESTART_CMD:-}" ]; then
    eval "$RESTART_CMD"
  else
    # Mismas opciones que el panel: sin ventana de QEMU y con el internet de la Mac.
    (cd "$CF_DIR" && python3 -B cfctl.py --device "$NAME" device stop &&
      { python3 -B cfctl.py --device "$NAME" device start --app-windows --network ||
        python3 -B cfctl.py --device "$NAME" device start --network; }) >/dev/null
  fi
}

connect() {
  command -v adb >/dev/null || die "falta adb"
  echo "Conectando con $SERIAL..."
  local i=0
  while :; do
    relink
    [ "$(a shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && break
    i=$((i + 1)); [ "$i" -gt "$WAIT" ] && no_answer
    sleep 2
  done
  local fp=""
  for i in 1 2 3 4 5 6 7 8 9 10; do
    fp="$(a shell getprop ro.build.fingerprint 2>/dev/null | tr -d '\r' || true)"
    [ -n "$fp" ] && break
    sleep 3
  done
  case "$fp" in
    *"/$BUILD:userdebug/"*) ;;
    "") die "ADB no responde de forma estable en $SERIAL" ;;
    *) die "esta correccion es solo para el build $BUILD (tienes $fp)" ;;
  esac
}

as_root() {
  a root >/dev/null || true
  local i=0
  until [ "$(a shell id -u 2>/dev/null | tr -d '\r')" = 0 ]; do
    i=$((i + 1)); [ "$i" -gt "$WAIT" ] && die "no se pudo obtener root"
    sleep 2; relink
  done
}

writable() {
  as_root
  local out
  out="$(a remount 2>&1 || true)"
  if ! a shell 'mount | grep -q " /system type overlay (rw"'; then
    case "$out" in *eboot*) ;; *) die "remount: $out" ;; esac
    restart; connect; as_root
    a remount >/dev/null 2>&1 || true
    a shell 'mount | grep -q " /system type overlay (rw"' || die "la particion system sigue sin admitir escritura"
  fi
}

install_all() {
  connect
  writable
  local sum
  sum="$(a shell sha256sum /system/bin/virtual_camera | cut -d' ' -f1)"
  a shell "mkdir -p /data/vcam-backup"
  if [ "$sum" = "$ORIGINAL" ]; then
    a shell "cp /system/bin/virtual_camera /system_ext/etc/selinux/system_ext_sepolicy.cil /system_ext/etc/selinux/system_ext_sepolicy_and_mapping.sha256 /data/vcam-backup/"
  elif ! a shell "[ -f /data/vcam-backup/virtual_camera ]"; then
    die "virtual_camera no es el original y no hay copia de seguridad"
  fi
  a push "$HERE/files/libvcamyuv.so" /system/lib64/libvcamyuv.so >/dev/null
  a push "$HERE/files/virtual_camera" /system/bin/virtual_camera >/dev/null
  a push "$HERE/files/add-policy.sh" $TMP/ >/dev/null
  a shell "chown root:root /system/lib64/libvcamyuv.so && chmod 644 /system/lib64/libvcamyuv.so && chmod 755 /system/bin/virtual_camera && restorecon /system/lib64/libvcamyuv.so /system/bin/virtual_camera && sh $TMP/add-policy.sh && sync"
  restart; connect
  a push "$HERE/files/broker.jar" $TMP/ >/dev/null
  a push "$HERE/files/run-broker.sh" $TMP/ >/dev/null
  a install -r -g "$HERE/files/probe.apk" >/dev/null
  echo "SELinux: $(a shell getenforce)"
  a shell "cmd -w virtual_camera enable_test_camera && cmd virtual_camera disable_test_camera" || die "virtual_camera sigue sin registrar camaras"
  echo "Instalacion correcta."
}

# virtual_camera keeps cameras whose owner died, so restarting it is what really removes them.
clear_cameras() {
  a shell "[ -f $TMP/broker.pid ] && kill \$(cat $TMP/broker.pid) 2>/dev/null; rm -f $TMP/broker.pid $TMP/broker.log; su 0 setprop ctl.stop virtual_camera; sleep 1"
}

test_camera() {
  connect
  local info id w h i=0 log
  info="$(a shell cat $TMP/broker.log | tr -d '\r')"
  set -- $info
  [ "${1:-}" = REGISTERED ] || die "primero abre Camara Virtual.command"
  id=$2; w=$4; h=$5
  a shell "am force-stop com.virtualcamera.probe; logcat -c; input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard"
  a shell "am start -n com.virtualcamera.probe/.ProbeActivity --es id $id --ei w $w --ei h $h --ei frames ${FRAMES:-600}" >/dev/null
  while :; do
    log="$(a logcat -d -s VcamProbe)"
    case "$log" in *DONE*|*FAILED*|*"ERROR "*) break ;; esac
    i=$((i + 1)); [ "$i" -gt "$((WAIT * 4))" ] && break
    sleep 2
  done
  a logcat -d -s VcamProbe VcamBroker VcamYuvShim | grep -v -- '---------' || true
  case "$log" in *DONE*) ;; *) die "la prueba no termino" ;; esac
  a exec-out su 0 cat /data/data/com.virtualcamera.probe/files/photo.jpg > "$HERE/foto.jpg"
  echo "Foto guardada en $HERE/foto.jpg"
}

stop_camera() {
  connect
  clear_cameras
  a shell "su 0 setprop ctl.start $CAMERA_HAL"
  echo "Camara virtual retirada."
}

uninstall_all() {
  connect
  writable
  a shell "[ -f /data/vcam-backup/virtual_camera ]" || die "no hay copia de seguridad"
  a shell "B=/data/vcam-backup; X=/system_ext/etc/selinux; cp \$B/virtual_camera /system/bin/ && cp \$B/system_ext_sepolicy.cil \$B/system_ext_sepolicy_and_mapping.sha256 \$X/ && rm -f /system/lib64/libvcamyuv.so && restorecon /system/bin/virtual_camera \$X/system_ext_sepolicy.cil \$X/system_ext_sepolicy_and_mapping.sha256 && sync"
  a uninstall com.virtualcamera.probe >/dev/null || true
  restart; connect
  echo "Archivos originales restaurados."
}

case "${1:-}" in
  install) install_all ;;
  test) test_camera ;;
  stop) stop_camera ;;
  uninstall) uninstall_all ;;
  *) sed -n '2,6p' "$0"; exit 1 ;;
esac
