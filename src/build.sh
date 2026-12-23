#!/bin/bash
# Recompila los componentes propios en Linux (Ubuntu 24.04). Resultado en src/build/.
# Requiere: clang lld patchelf default-jdk-headless dalvik-exchange aapt zipalign apksigner android-sdk-platform-23
#   IMG  = particion system extraida de la imagen 14781626 (carpeta que contiene bin/ y lib64/)
#   HDR  = carpeta con android_bionic, android_frameworks_native y android_system_logging (LineageOS, rama lineage-23.2)
set -euo pipefail
cd "$(dirname "$0")"
: "${IMG:?}" "${HDR:?}"
OUT="$PWD/build"; W="$(mktemp -d)"; L="$IMG/lib64"
clang --target=aarch64-linux-android35 -std=c11 -O3 -fPIC -shared -Wall -Wextra -fvisibility=hidden \
  -nostdlib -nostdlibinc -fno-stack-protector \
  -isystem "$HDR/android_bionic/libc/include" -isystem "$HDR/android_bionic/libc/kernel/uapi" \
  -isystem "$HDR/android_bionic/libc/kernel/uapi/asm-arm64" -isystem "$HDR/android_bionic/libc/kernel/android/uapi" \
  -isystem "$HDR/android_frameworks_native/opengl/include" \
  -isystem "$HDR/android_frameworks_native/libs/nativewindow/include" \
  -isystem "$HDR/android_frameworks_native/libs/arect/include" \
  -isystem "$HDR/android_system_logging/liblog/include" \
  -fuse-ld=lld -Wl,-soname,libvcamyuv.so -Wl,-z,max-page-size=16384 -Wl,--hash-style=gnu -Wl,-z,defs \
  vcam_yuv_shim.c -o "$OUT/libvcamyuv.so" \
  "$L/libEGL.so" "$L/libGLESv2.so" "$L/libnativewindow.so" "$L/liblog.so" "$L/bootstrap/libc.so" "$L/bootstrap/libdl.so"
cp "$IMG/bin/virtual_camera" "$OUT/virtual_camera"
patchelf --add-needed libvcamyuv.so "$OUT/virtual_camera"
mkdir -p "$W/stubs" "$W/broker" "$W/probe"
javac -nowarn -source 8 -target 8 -d "$W/stubs" $(find android-stubs -name '*.java')
javac -nowarn -source 8 -target 8 -cp "$W/stubs" -d "$W/broker" $(find broker/src -name '*.java')
javac -nowarn -source 8 -target 8 -cp "$W/stubs" -d "$W/probe" $(find probe/src -name '*.java')
dalvik-exchange --dex --min-sdk-version=26 --output="$W/broker/classes.dex" "$W/broker"
dalvik-exchange --dex --min-sdk-version=26 --output="$W/probe/classes.dex" "$W/probe"
(cd "$W/broker" && zip -q "$W/broker.jar" classes.dex)
aapt package -f -M probe/AndroidManifest.xml -I /usr/lib/android-sdk/platforms/android-23/android.jar -F "$W/probe-u.apk"
(cd "$W/probe" && zip -q "$W/probe-u.apk" classes.dex)
zipalign -f 4 "$W/probe-u.apk" "$W/probe.apk"
keytool -genkeypair -keystore "$W/k.jks" -storepass android -alias k -keyalg RSA -dname CN=test -validity 9999 2>/dev/null
apksigner sign --ks "$W/k.jks" --ks-pass pass:android --min-sdk-version 29 "$W/probe.apk"
cp "$W/broker.jar" "$W/probe.apk" "$OUT/"
ls -l "$OUT"
