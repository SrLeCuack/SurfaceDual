#!/bin/bash
# Compila el overlay del framework (RutaA/fase4/overlay/SurfaceDualFramework.apk), el de SystemUI (SurfaceDualSystemUI.apk) y las sondas del modo escritorio
# (sondas/<nombre> → sondas/<nombre>.apk, desactivadas de fábrica) con las herramientas del launcher.
# preparar.sh las copia a /system_ext/overlay. Uso (Git Bash): bash RutaA/fase4/overlay/compilar.sh
set -e
cd "$(dirname "$0")"; H=$(realpath ../../../herramientas); BT=$(ls -d $H/sdk/build-tools/*); AJ=$H/sdk/platforms/android-37.0/android.jar
compilar() {   # <carpeta con AndroidManifest.xml y res> <apk de salida>
  local B=build; rm -rf $B; mkdir $B
  "$BT/aapt2.exe" compile --dir "$1/res" -o $B/res.zip
  "$BT/aapt2.exe" link -o $B/base.apk --manifest "$1/AndroidManifest.xml" -I "$AJ" --min-sdk-version 34 --target-sdk-version 36 --no-resource-deduping $B/res.zip   # sin deduplicar: un overlay necesita repetir en values-land lo que el destino define ahí (5/12)
  "$BT/zipalign.exe" -f -p 4 $B/base.apk $B/alineado.apk
  cmd //c "$(cygpath -w $BT/apksigner.bat)" sign --ks "$(cygpath -w $H/debug.keystore)" --ks-pass pass:android \
    --out "$(cygpath -w "$2")" "$(cygpath -w $B/alineado.apk)"
  rm -rf $B; ls -l "$2"
}
compilar . SurfaceDualFramework.apk
compilar systemui SurfaceDualSystemUI.apk   # barra de título de las ventanas (1.1.2, punto 5)
for d in sondas/*/; do compilar "${d%/}" "${d%/}.apk"; done
