#!/bin/bash
# Doble clic: enciende el teléfono, conecta la cámara y abre el panel. Se puede cerrar esta ventana.
KIT="$(cd "$(dirname "$0")" && pwd)"
# Si esta es la copia del Escritorio, usa la carpeta de instalacion.
[ -f "$KIT/panel/panel.py" ] || KIT="$HOME/virtual-android-camera/camara-virtual"
export PATH="/opt/homebrew/bin:/usr/local/bin:$PATH"
if [ ! -f "$KIT/panel/panel.py" ]; then
  echo "No encuentro la carpeta $KIT"; read -r -p "Pulsa Enter para cerrar."; exit 1
fi
echo "Abriendo el panel de la camara virtual..."
if python3 -B "$KIT/panel/panel.py"; then
  echo "Listo. El panel esta en tu navegador; ya puedes cerrar esta ventana."
else
  read -r -p "Algo fallo. Pulsa Enter para cerrar."
fi
