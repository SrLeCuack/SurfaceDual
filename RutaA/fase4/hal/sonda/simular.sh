#!/bin/bash
# Pruebas de la sonda de GPU (issue #14). WSL root:  bash RutaA/fase4/hal/sonda/simular.sh
# 1) Simulación de la decisión (simular.cpp: sonda.cpp real con el hijo, las propiedades y las rutas sustituidos; corre en WSL, sin GPU).
# 2) Compila prueba_vm (hijo real: clear D3D12 + dibujo por Mesa, sin tocar propiedades ni marcas) en /tmp/sonda_sim/prueba_vm para
#    correrlo en la VM:  adb push /tmp/sonda_sim/prueba_vm /data/local/tmp/ && adb shell /data/local/tmp/prueba_vm 5
#    (X1 4/12: clear 68-78 ms, fin 188-233 ms, salida 0). Con -DSIN_DRAW (draw perdido, como el X2) debe salir 21.
set -e
H=$(cd "$(dirname "$0")/.." && pwd); S=$(cd "$H/../../.." && pwd); T=/tmp/sonda_sim; rm -rf $T; mkdir -p $T/inc/android $T/inc/sys $T/inc/cutils
NDKT=$S/herramientas/ndk/android-ndk-r27c/toolchains/llvm/prebuilt/linux-x86_64; SYS=$NDKT/sysroot/usr/include
cp -r $SYS/EGL $SYS/GLES2 $SYS/KHR $T/inc/
cat > $T/inc/android/log.h <<'H'
#pragma once
#include <stdio.h>
enum { ANDROID_LOG_INFO = 4, ANDROID_LOG_WARN = 5, ANDROID_LOG_ERROR = 6 };
#define __android_log_print(p, tag, ...) (fprintf(stderr, "  log: " __VA_ARGS__), fprintf(stderr, "\n"))
H
echo '#pragma once
#define PROP_VALUE_MAX 92
int __system_property_get(const char *, char *); int __system_property_set(const char *, const char *);' > $T/inc/sys/system_properties.h
echo '#pragma once
typedef struct native_handle { int version, numFds, numInts; int data[0]; } native_handle_t;' > $T/inc/cutils/native_handle.h
DX=$(find /opt/mesa/src/subprojects -path '*/include/directx/d3d12.h' -print -quit); DX=${DX%/include/directx/d3d12.h}
clang++ -std=c++20 -O1 -w -D__GBM__ -I$T/inc -I$DX/include -I$DX/include/wsl/stubs $H/sonda/simular.cpp $DX/src/dxguids.cpp -ldl -Wl,--unresolved-symbols=ignore-all -o $T/sim
X1=qcdx8380.inf_arm64_8053adc44985505a; X2=qcdx8480.inf_arm64_41f82576e8525bff; D=$T/r/data/vendor/sdgpu; falla=0
nuevo() { rm -rf $T/r; mkdir -p $D $T/r/vendor/lib64/wsl; [ -z "$1" ] || echo "$1" > $T/r/vendor/lib64/wsl/version_umd.txt; }
# caso <nombre> <gpu_cpu esperado> <SIM> [FUERZA]
caso() { local s; s=$(SIM=$3 FUERZA=${4:-auto} $T/sim $T/r 2>$T/err) || true
  if echo "$s" | grep -q "vendor.sd.gpu_cpu=$2 "; then echo "OK    $1 -> gpu_cpu=$2   [$(grep -o 'gpu_cpu=.*' $T/err | head -1)]"; else echo "FALLA $1: esperado gpu_cpu=$2, salió: $s $(cat $T/err)"; falla=1; fi; }
hay() { [ -e $D/$1 ] && echo "      marca $1: '$(cat $D/$1)'" || echo "      sin marca $1"; }
echo "== X1 (qcdx8380)"
nuevo $X1; caso "X1 todo bien" 0 ok; hay pendiente
nuevo $X1; caso "X1 clear falla" 1 clearfalla
nuevo $X1; caso "X1 clear cuelga" 1 clearcuelga
nuevo $X1; caso "X1 draw sale mal (pixel no verde)" 1 drawmal
nuevo $X1; caso "X1 draw cuelga" 1 drawcuelga
nuevo $X1; caso "X1 draw cae" 1 drawcae
nuevo $X1; caso "X1 EGL no se puede preparar (inconcluso: vale el clear)" 0 eglfalla
nuevo $X1; caso "X1 EGL se cuelga antes del draw (inconcluso)" 0 eglcuelga
nuevo $X1; caso "X1 EGL cae antes del draw (inconcluso: el cargador aborta si no hay driver)" 0 eglcae
nuevo $X1; caso "X1 forzado cpu" 1 ok cpu; caso "X1 forzado gpu" 0 clearfalla gpu
echo "== X2 (qcdx8480)"
nuevo $X2; t0=$(date +%s%N); caso "X2 auto: veto sin probar (aunque la prueba pasaria)" 1 ok; echo "      $(( ($(date +%s%N)-t0)/1000000 )) ms"; hay pendiente
nuevo $X2; caso "X2 probar: driver arreglado -> GPU" 0 ok probar
nuevo $X2; caso "X2 probar: draw cuelga (WSL#42101)" 1 drawcuelga probar; hay cuelgue
caso "X2 probar otra vez con el mismo driver: no se repite (aunque ahora pasaria)" 1 ok probar
nuevo $X2; caso "X2 probar: draw se pierde (WSL#42101)" 1 drawmal probar; hay cuelgue
nuevo $X2; caso "X2 probar: EGL no se prepara -> CPU (el clear no dice nada)" 1 eglfalla probar
nuevo $X2; caso "X2 probar: EGL se cuelga -> CPU" 1 eglcuelga probar
nuevo $X2; caso "X2 con gpu: no fuerza, vale como probar (draw cuelga -> CPU)" 1 drawcuelga gpu; hay cuelgue
nuevo $X2; caso "X2 con gpu y driver arreglado -> GPU" 0 ok gpu
nuevo $X2; mkdir $D/cuelgue; caso "X2 probar con marca de cuelgue ilegible: CPU sin probar" 1 ok probar; rmdir $D/cuelgue
echo "== Marcas de cuelgue por driver"
nuevo $X1; printf %s $X1 > $D/pendiente; caso "pendiente de un arranque anterior -> CPU y marca cuelgue" 1 ok; hay cuelgue
caso "mismo driver: sigue en CPU sin probar" 1 ok; hay cuelgue
echo "qcdx8380.inf_arm64_otro" > $T/r/vendor/lib64/wsl/version_umd.txt; caso "driver nuevo: se vuelve a probar -> GPU" 0 ok; hay cuelgue
nuevo $X1; printf %s qcdx8380.inf_arm64_viejo > $D/pendiente; caso "pendiente de OTRO driver: se prueba ya" 0 ok; hay pendiente
nuevo $X1; caso "X1 draw cuelga y el hijo muere: sin marca (se reintenta en el siguiente arranque)" 1 drawcuelga; hay cuelgue
nuevo $X1; : > $D/cuelgue; caso "cuelgue antiguo (1.1.1, sin paquete): CPU sin probar, como en la 1.1.1" 1 ok; hay cuelgue
nuevo $X1; : > $D/pendiente; caso "pendiente antiguo (1.1.1, sin paquete): CPU y marca cuelgue" 1 ok; hay cuelgue
nuevo $X2; : > $D/cuelgue; caso "X2 probar con cuelgue antiguo: se prueba (driver arreglado -> GPU)" 0 ok probar
nuevo $X1; : > $D/cuelgue; caso "X1 probar con cuelgue antiguo: se prueba" 0 ok probar
nuevo $X2; : > $D/cuelgue; caso "X2 gpu con cuelgue antiguo: se prueba" 0 ok gpu
nuevo $X2; : > $D/pendiente; caso "X2 probar con pendiente antiguo: se prueba" 0 ok probar
nuevo $X2; : > $D/pendiente; caso "X2 gpu con pendiente antiguo: se prueba" 0 ok gpu
nuevo $X2; : > $D/cuelgue; caso "X2 auto con cuelgue antiguo: veto" 1 ok
nuevo ""; : > $D/cuelgue; caso "sin version_umd y cuelgue vacio: CPU" 1 ok
nuevo ""; caso "sin version_umd: CPU sin probar (no se sabe si es un X2)" 1 ok; hay pendiente
[ $falla = 0 ] && echo "SIMULACION OK" || { echo "SIMULACION CON FALLOS"; exit 1; }
# prueba_vm para la VM (mismas opciones que hal/compilar.sh)
CXX="clang++ --target=aarch64-linux-android35 --sysroot=$NDKT/sysroot -resource-dir=$NDKT/lib/clang/18 -march=armv8.2-a -mno-outline-atomics -std=c++20 -O2 -fPIC -D__ANDROID_VENDOR__ -DBINDER_STABILITY_SUPPORT -I/opt/fase4/binder_ndk/include_cpp -I/opt/fase4/binder_ndk/include_ndk -I/opt/fase4/binder_ndk/include_platform -I$H/gen/include -Wno-unused-command-line-argument -fuse-ld=lld -stdlib=libc++ -static-libstdc++ -rtlib=compiler-rt --unwindlib=libunwind"
for v in "" -DSIN_DRAW; do
  $CXX -w $v -I$DX/include -I$DX/include/wsl/stubs -I/opt/mesa/src/include/android_stub -fPIE -pie $H/sonda/prueba_vm.cpp /opt/fase4/hal/dxguids.o -lbinder_ndk -L/opt/mesa/build/src/android_stub -lcutils -llog -Wl,--unresolved-symbols=ignore-in-object-files -ldl -lEGL -lGLESv2 -o $T/prueba_vm${v:+_sin_draw}
done
ls $T/prueba_vm $T/prueba_vm_sin_draw
