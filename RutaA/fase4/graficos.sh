#!/bin/bash
# Fase 4: gráficos nativos para el AOSP de la VM de Hyper-V. Mesa d3d12 como EGL de Android, D3D12/DXCore de Microsoft
# y el UMD de Qualcomm, adaptados a Bionic (fase 1). Van en su propia partición erofs "sdgraficos", montada en
# /vendor/lib64/wsl (el vendor de super tiene 68 MB fijos), con enlaces desde /vendor/lib64 y /vendor/lib64/egl.
# Uso (WSL root, lo llama preparar.sh):  graficos.sh <dir del vendor> <salida.erofs>
set -e
V=$1; SAL=$2; F=$(cd "$(dirname "$0")" && pwd); RA=$(dirname "$F"); R=/tmp/rutaa; M=/opt/mesa26/build
. "$F/paso.sh"
G=/opt/fase4/graficos; rm -rf $G; mkdir -p $G
sd_paso correr "$RA/fase1/correr.sh"   # libs glibc adaptadas a Bionic y la capa libglibcshim (con las sd_*)

# Autocomprobación de la redirección de rutas del shim (misma función que compila correr.sh).
{ echo '#include <stdio.h>'; echo '#include <stdlib.h>'; echo '#include <string.h>'; echo '#include <limits.h>'; echo '#include <assert.h>'
  sed -n '/^static const char \*ruta_wsl/,/^}/p' "$RA/fase1/glibcshim.c"
  cat <<'C'
int main(void) { char b[PATH_MAX];
  assert(!strcmp(ruta_wsl("/usr/lib/wsl/drivers/qcdx.inf_x/libqc.so", b), "/vendor/lib64/wsl/libqc.so"));
  assert(!strcmp(ruta_wsl("/usr/lib/wsl/drivers/qcdx.inf_x", b), "/vendor/lib64/wsl"));
  assert(!strcmp(ruta_wsl("/usr/lib/wsl/lib/libd3d12.so", b), "/vendor/lib64/wsl/libd3d12.so"));
  assert(!strcmp(ruta_wsl("/usr/lib/wsl", b), "/vendor/lib64/wsl"));
  assert(!strcmp(ruta_wsl("/dev/dxg", b), "/dev/dxg")); return 0; }
C
} > /tmp/prueba_ruta.c
clang -o /tmp/prueba_ruta /tmp/prueba_ruta.c && /tmp/prueba_ruta

UMD=$(cat $R/umd_ruta.txt)   # el que eligió correr.sh (el que usa Windows)
for n in libglibcshim.so libdxcore.so libd3d12.so libd3d12core.so libstdc++.so.6 libgcc_s.so.1; do cp $R/system/lib64/$n $G/; done
for n in libqcdx12arm64wslum.so qcgpuarm64compilercore.so; do cp "$R$UMD/$n" $G/; done
basename "$UMD" > $G/version_umd.txt   # si Windows actualiza el driver de la GPU, hay que regenerar (UMD y KMD deben casar)
# Las libs de Microsoft/Qualcomm piden rutas /usr/lib/wsl/... (las da el host): se desvían a las sd_* del shim.
# sigaction: struct de glibc distinto del de Bionic (lo traduce el shim; lo usa el compilador de shaders).
printf '%s\n' "dlopen sd_dlopen" "fopen sd_fopen" "open sd_open" "access sd_access" "stat sd_stat" "lstat sd_lstat" \
  "opendir sd_opendir" "readlink sd_readlink" "realpath sd_realpath" "sigaction sd_sigaction" > /tmp/sd_simbolos.txt
for n in libdxcore.so libd3d12.so libd3d12core.so libqcdx12arm64wslum.so qcgpuarm64compilercore.so; do
  patchelf --rename-dynamic-symbols /tmp/sd_simbolos.txt $G/$n
done
# malloc y compañía pasan por el shim (cola con canario: glibcshim.c), y sysconf/mallinfo se traducen. También en libstdc++ y
# libgcc_s: liberan lo que piden las otras (operator delete), y un bloque con cola liberado sin mirar no avisaría.
printf '%s\n' "malloc sd_malloc" "calloc sd_calloc" "realloc sd_realloc" "free sd_free" "posix_memalign sd_posix_memalign" \
  "aligned_alloc sd_aligned_alloc" "sysconf sd_sysconf" "mallinfo sd_mallinfo" > /tmp/sd_malloc.txt
for n in libdxcore.so libd3d12.so libd3d12core.so libqcdx12arm64wslum.so qcgpuarm64compilercore.so libstdc++.so.6 libgcc_s.so.1; do
  patchelf --rename-dynamic-symbols /tmp/sd_malloc.txt $G/$n
done
# Falla aquí, con un mensaje claro, si el controlador pide funciones de glibc que el shim no tiene (issue #11).
bash "$RA/fase1/comprobar_simbolos.sh" $G "$RA/bionic"
# Mesa con llvmpipe además de d3d12 (RutaA/fase1b/compilar_mesa_cpu.sh): el modo compatible (sonda, vendor.sd.gpu_cpu=1) dibuja por
# CPU donde la GPU por Hyper-V falla (Snapdragon X2, microsoft/WSL#42101; 28/11). Sin ese build, el de siempre (solo d3d12).
MG=$M; [ -f /opt/mesa26/build_cpu/src/gallium/targets/dri/libgallium_dri.so ] && MG=/opt/mesa26/build_cpu
cp $MG/src/egl/libEGL.so $G/libEGL_mesa.so; cp $MG/src/mesa/glapi/es2api/libGLESv2.so $G/libGLESv2_mesa.so
cp $MG/src/gallium/targets/dri/libgallium_dri.so $G/
# Vulkan (28/11, issue #8): dozen (Vulkan sobre D3D12) como ICD "surfacedual"; solo con VULKAN=1 (HMI = módulo hwvulkan, comprobado con llvm-nm).
if [ "${VULKAN:-1}" = 1 ]; then cp $M/src/microsoft/vulkan/libvulkan_dzn.so $G/vulkan.surfacedual.so; patchelf --remove-rpath $G/vulkan.surfacedual.so; fi
# libd3d12/libd3d12core traen RUNPATH "$$$$ORIGIN:$ORIGIN" (el enlazador de Bionic avisa en cada carga); sobran.
for n in libEGL_mesa.so libGLESv2_mesa.so libgallium_dri.so libd3d12.so libd3d12core.so; do patchelf --remove-rpath $G/$n; done
patchelf --set-soname libEGL_mesa.so $G/libEGL_mesa.so; patchelf --set-soname libGLESv2_mesa.so $G/libGLESv2_mesa.so
for n in $(ls $G); do setfattr -n security.selinux -v u:object_r:same_process_hal_file:s0 $G/$n; done
setfattr -n security.selinux -v u:object_r:same_process_hal_file:s0 $G
# Gralloc propio sobre D3D12 (hal/gralloc): reemplaza al allocator y al mapper "ranchu" (memoria de QEMU).
sd_paso hal "$F/hal/compilar.sh"
AL=android.hardware.graphics.allocator-service.ranchu; HWC=android.hardware.graphics.composer3-service.ranchu
cp /opt/fase4/hal/$AL /opt/fase4/hal/$HWC /opt/fase4/hal/mapper.ranchu.so $G/
setfattr -n security.selinux -v u:object_r:same_process_hal_file:s0 $G/mapper.ranchu.so
setfattr -n security.selinux -v u:object_r:hal_graphics_allocator_default_exec:s0 $G/$AL
# Composer propio (hal/composer): pantalla real y envío al Visor por vsock (RutaA/fase4/pantalla_protocolo.md).
setfattr -n security.selinux -v u:object_r:hal_graphics_composer_default_exec:s0 $G/$HWC
cp /opt/fase4/hal/sdaudio $G/
setfattr -n security.selinux -v u:object_r:hal_graphics_composer_default_exec:s0 $G/sdaudio
# Sonda de GPU (28/11, modo compatible): mismo dominio que el composer (ya abre /dev/dxg); la lanza init antes de SurfaceFlinger.
cp /opt/fase4/hal/sdsonda $G/
setfattr -n security.selinux -v u:object_r:hal_graphics_composer_default_exec:s0 $G/sdsonda
# Vídeo por la GPU de la VM (Codec2 c2.surfacedual.*): driver VA de Mesa d3d12, libva y el servicio, que sustituye al
# de goldfish (mismo .rc, misma instancia "default" del manifiesto; dominio mediacodec).
sd_paso video "$F/video/compilar_android.sh"; sd_paso codec2 "$F/hal/codec2/compilar.sh"
C2=android.hardware.media.c2-service.surfacedual
cp /opt/fase4/video/d3d12_drv_video.so /opt/fase4/video/inst/lib/libva.so /opt/fase4/video/inst/lib/libva-drm.so $G/
for n in d3d12_drv_video.so libva.so libva-drm.so; do setfattr -n security.selinux -v u:object_r:same_process_hal_file:s0 $G/$n; done
mkfs.erofs -zlz4hc,12 -b4096 -T1230768000 --mount-point=/vendor/lib64/wsl $SAL $G >/dev/null
ls -la $SAL

# En el vendor: punto de montaje, enlaces donde Android busca (sphal: /vendor/lib64 y /vendor/lib64/egl) y etiquetas.
mkdir -p $V/lib64/wsl; setfattr -n security.selinux -v u:object_r:same_process_hal_file:s0 $V/lib64/wsl
for n in libglibcshim.so libdxcore.so libd3d12.so libd3d12core.so libstdc++.so.6 libgcc_s.so.1 libgallium_dri.so libva.so libva-drm.so; do
  ln -sfn wsl/$n $V/lib64/$n; setfattr -h -n security.selinux -v u:object_r:same_process_hal_file:s0 $V/lib64/$n
done
ln -sfn ../../lib64/wsl/$HWC $V/bin/hw/$HWC; setfattr -h -n security.selinux -v u:object_r:hal_graphics_composer_default_exec:s0 $V/bin/hw/$HWC
ln -sfn ../../lib64/wsl/$AL $V/bin/hw/$AL; setfattr -h -n security.selinux -v u:object_r:hal_graphics_allocator_default_exec:s0 $V/bin/hw/$AL
C2G=android.hardware.media.c2-service-goldfish   # sin hwcodec de QEMU no ofrecía nada; su ruta la usan el .rc y SELinux
# En el vendor, no enlazado a wsl/: el enlazador elige la sección de ld.config por la ruta real (en wsl/ no ve libcodec2_vndk).
cp /opt/fase4/hal/codec2/$C2 $V/bin/hw/$C2G; setfattr -n security.selinux -v u:object_r:mediacodec_exec:s0 $V/bin/hw/$C2G
cp "$F/hal/codec2/seccomp.policy" $V/etc/seccomp_policy/surfacedual-c2.policy   # lo carga main() (SetUpMinijail)
setfattr -n security.selinux -v u:object_r:vendor_configs_file:s0 $V/etc/seccomp_policy/surfacedual-c2.policy
# Lista de códecs: fuera las entradas de goldfish (sin hwcodec de QEMU no existen) y media_codecs_google_video.xml (que solo
# traía goldfish) pasa a ser la nuestra, con límites y rendimiento medidos. Rango 0x100 del almacén < 0x200 de c2.android.*.
perl -0pi -e 's{\s*<MediaCodec name="c2\.goldfish\.[^"]*".*?</MediaCodec>}{}gs' $V/etc/media_codecs.xml
! grep -q goldfish $V/etc/media_codecs.xml
cp "$F/hal/codec2/media_codecs_surfacedual.xml" $V/etc/media_codecs_google_video.xml
for x in media_codecs.xml media_codecs_google_video.xml; do setfattr -n security.selinux -v u:object_r:vendor_configs_file:s0 $V/etc/$x; done
ln -sfn ../wsl/mapper.ranchu.so $V/lib64/hw/mapper.ranchu.so; setfattr -h -n security.selinux -v u:object_r:same_process_hal_file:s0 $V/lib64/hw/mapper.ranchu.so
for n in libEGL_mesa.so libGLESv2_mesa.so; do
  ln -sfn ../wsl/$n $V/lib64/egl/$n; setfattr -h -n security.selinux -v u:object_r:same_process_hal_file:s0 $V/lib64/egl/$n
done
if [ "${VULKAN:-1}" = 1 ]; then
  ln -sfn ../wsl/vulkan.surfacedual.so $V/lib64/hw/vulkan.surfacedual.so; setfattr -h -n security.selinux -v u:object_r:same_process_hal_file:s0 $V/lib64/hw/vulkan.surfacedual.so
  # Se quita la línea del emulador: ro.hardware.vulkan lo fija vendor.sdgpu.rc según la sonda (surfacedual con GPU; 0 en modo compatible).
  sed -i '/^ *setprop ro.hardware.vulkan /d' $V/etc/init/hw/init.ranchu.rc
  ! grep -q 'setprop ro.hardware.vulkan' $V/etc/init/hw/init.ranchu.rc
fi
# El .rc del emulador fija ro.hardware.egl=emulation (libEGL de gfxstream); aquí, Mesa.
sed -i 's|setprop ro.hardware.egl \${ro.boot.hardwareegl:-emulation}|setprop ro.hardware.egl mesa|' $V/etc/init/hw/init.ranchu.rc
grep -q 'setprop ro.hardware.egl mesa' $V/etc/init/hw/init.ranchu.rc
setfattr -n security.selinux -v u:object_r:vendor_configs_file:s0 $V/etc/init/hw/init.ranchu.rc
# Audio comparte el dominio del composer para reutilizar su acceso a vsock.
# Modo compatible (28/11): allocator, composer y Codec2 ya no arrancan solos (disabled; y fuera su arranque por propiedad en el .rc del
# emulador): vendor.sdgpu.rc los inicia tras la sonda, en post-fs-data, antes de surfaceflinger (class core, en boot).
for f in android.hardware.graphics.allocator-service.ranchu.rc hwc3.rc android.hardware.media.c2-service-goldfish.rc; do
  sed -i 's/^\(service .*\)$/\1\n    disabled/' $V/etc/init/$f
  [ "$(grep -c '^    disabled$' $V/etc/init/$f)" = 1 ]
  setfattr -n security.selinux -v u:object_r:vendor_configs_file:s0 $V/etc/init/$f
done
sed -i '/^    start vendor.graphics.allocator.ranchu$/d' $V/etc/init/hw/init.ranchu.rc
! grep -q '^    start vendor.graphics.allocator.ranchu$' $V/etc/init/hw/init.ranchu.rc
cat > $V/etc/init/vendor.sdgpu.rc <<'RC'
# La sonda decide vendor.sd.gpu_cpu (RutaA/fase4/hal/sonda). exec_start bloquea init hasta que acaba (3 s por etapa como mucho), así
# surfaceflinger (boot) y los HAL nacen después. ro.boot.sd_gpu=cpu|gpu (androidboot.sd_gpu del bootconfig) fuerza el modo;
# probar = el Snapdragon X2 no se veta y decide la prueba (clear + dibujo, 3 etapas de 3 s + 1 s de recogida como mucho: por eso timeout_period 12).
service vendor.sdgpu_sonda /vendor/lib64/wsl/sdsonda
    seclabel u:r:hal_graphics_composer_default:s0
    user system
    group graphics
    oneshot
    disabled
    timeout_period 12

# Caché de la sonda (G4, 30/11): se graba solo cuando Android terminó de arrancar con GPU; el arranque que la usa la borra.
service vendor.sdgpu_ok /vendor/lib64/wsl/sdsonda ok
    seclabel u:r:hal_graphics_composer_default:s0
    user system
    group graphics
    oneshot
    disabled

on property:sys.boot_completed=1 && property:vendor.sd.gpu_cpu=0
    start vendor.sdgpu_ok

on post-fs-data
    mkdir /data/vendor/sdgpu 0770 system system
    restorecon /data/vendor/sdgpu
    setprop vendor.sd.gpu_force ${ro.boot.sd_gpu:-auto}
    setprop vendor.mesa.gallium.driver d3d12
    exec_start vendor.sdgpu_sonda
    start vendor.graphics.allocator.ranchu
    start vendor.hwcomposer-3
    start android-hardware-media-c2-goldfish

# vendor.sd.vk lo fija la sonda; con VULKAN=1 el .rc de abajo lo pasa a ro.hardware.vulkan.
# Si la sonda no llegó a decidir (no arrancó o se cayó el proceso que la lleva): modo compatible, que no necesita GPU; los HAL
# que ya nacieron sin la propiedad se reinician para leerla (su onrestart reinicia surfaceflinger).
on boot && property:vendor.sd.gpu_cpu=
    setprop vendor.sd.gpu_cpu 1
    setprop vendor.mesa.gallium.driver llvmpipe
    restart vendor.graphics.allocator.ranchu
    restart vendor.hwcomposer-3
    restart android-hardware-media-c2-goldfish

# Hilos de llvmpipe (29/11): SurfaceFlinger y la app sumaban 16 en 8 vCPU (hipótesis, sin medir); 6 por omisión, androidboot.sd_lp=N para A/B.
# Mesa d3d12 (modo GPU) no los usa, así que va sin condición.
on init
    export LP_NUM_THREADS ${ro.boot.sd_lp:-6}
RC
if [ "${VULKAN:-1}" = 1 ]; then
  # Justo tras la sonda y antes de boot (surfaceflinger, apps): con GPU "surfacedual", en modo compatible 0.
  # Y el mismo criterio para lo que anuncia el XML de permisos (preparar.sh deja honesto_surfacedual.xml y honesto_0.xml en /vendor/etc/sd).
  sed -i 's#^    exec_start vendor.sdgpu_sonda$#&\n    setprop ro.hardware.vulkan ${vendor.sd.vk:-0}\n    mount none /vendor/etc/sd/honesto_${vendor.sd.vk:-0}.xml /vendor/etc/permissions/surfacedual_honesto.xml bind#' $V/etc/init/vendor.sdgpu.rc
  grep -q 'honesto_' $V/etc/init/vendor.sdgpu.rc
  grep -q 'setprop ro.hardware.vulkan' $V/etc/init/vendor.sdgpu.rc
fi
setfattr -n security.selinux -v u:object_r:vendor_configs_file:s0 $V/etc/init/vendor.sdgpu.rc
cat > $V/etc/init/vendor.sdaudio.rc <<'RC'
service vendor.sdaudio /vendor/lib64/wsl/sdaudio
    class hal
    user system
    group audio
RC
setfattr -n security.selinux -v u:object_r:vendor_configs_file:s0 $V/etc/init/vendor.sdaudio.rc
# Densidad que SurfaceFlinger exige (pantalla 2880x1920 a 267 dpi).
printf '\n# SurfaceDual Hyper-V\nro.sf.lcd_density=320\nro.surface_flinger.max_frame_buffer_acquired_buffers=3\nro.surface_flinger.use_content_detection_for_refresh_rate=true\nro.surface_flinger.set_idle_timer_ms=1500\nro.surface_flinger.set_touch_timer_ms=2000\n' >> $V/build.prop   # tasas 120/60/48 del composer (29/11): SF elige según contenido, baja tras 1,5 s quieto y sube al tocar
# /dev/dxg nace 0600 root: como cualquier GPU de Android (kgsl, mali), lo abren todas las apps; SELinux limita por gpu_device.
printf '\n# GPU de Hyper-V (dxgkrnl) y fences de D3D12 como sync_file (RutaA/fase4/sdsync_contrato.md)\n/dev/dxg                  0666   root       root\n/dev/sdsync               0666   root       root\n' >> $V/etc/ueventd.rc
setfattr -n security.selinux -v u:object_r:vendor_configs_file:s0 $V/etc/ueventd.rc
cat >> $V/etc/selinux/vendor_file_contexts <<'FC'
/(vendor|system/vendor)/lib(64)?/wsl(/.*)?   u:object_r:same_process_hal_file:s0
/(vendor|system/vendor)/lib64/wsl/android\.hardware\.graphics\.allocator-service\.ranchu   u:object_r:hal_graphics_allocator_default_exec:s0
/(vendor|system/vendor)/lib64/wsl/android\.hardware\.graphics\.composer3-service\.ranchu   u:object_r:hal_graphics_composer_default_exec:s0
/(vendor|system/vendor)/lib64/wsl/sdaudio   u:object_r:hal_graphics_composer_default_exec:s0
/(vendor|system/vendor)/lib64/wsl/sdsonda   u:object_r:hal_graphics_composer_default_exec:s0
/data/vendor/sdgpu(/.*)?   u:object_r:sdgpu_data_file:s0
/dev/dxg                     u:object_r:gpu_device:s0
/dev/sdsync                  u:object_r:gpu_device:s0
FC
setfattr -n security.selinux -v u:object_r:vendor_configs_file:s0 $V/etc/selinux/vendor_file_contexts
