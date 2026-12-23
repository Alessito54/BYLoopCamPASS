#!/system/bin/sh
# SwiftShader compiles shaders to machine code at run time. Cuttlefish already allows that
# (execmem) to surfaceflinger and other graphics processes; virtual_camera needs it too.
set -e
X=/system_ext/etc/selinux
R='(allow virtual_camera self (process (execmem)))'
if ! grep -qF "$R" $X/system_ext_sepolicy.cil; then
  printf '\n%s\n' "$R" >> $X/system_ext_sepolicy.cil
  # A different hash makes init rebuild the policy instead of using the precompiled one.
  echo "vcam-$(sha256sum < $X/system_ext_sepolicy.cil | cut -c1-59)" > $X/system_ext_sepolicy_and_mapping.sha256
fi
restorecon $X/system_ext_sepolicy.cil $X/system_ext_sepolicy_and_mapping.sha256
