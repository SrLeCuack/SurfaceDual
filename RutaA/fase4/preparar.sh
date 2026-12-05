#!/bin/bash
# Fase 4, puerta 2: nuestro AOSP 17 arranca en la VM de Hyper-V hasta montar system/vendor desde super (first stage).
# Disco 0: GRUB + kernel Android + ramdisk (del emulador, con fstab propio y bootconfig para Hyper-V). Disco 1: system.img.
#   wsl -u root -e bash /mnt/c/SurfaceDual/RutaA/fase4/preparar.sh
set -e
F=$(cd "$(dirname "$0")" && pwd); . "$F/paso.sh"; S=$(cd "$F/../.." && pwd); W=/opt/fase4; K=/opt/kernel/src
IMG=$S/F2/imagenes/android-37/arm64-v8a
# Arranque verificado propio (AVB, 18/11): vbmeta firmada con NUESTRA clave RSA-4096 (no la de Google) y dm-verity obligatorio
# en system, vendor, product, system_ext y sdgraficos; estado honesto "yellow". VERIFICADO=0 lo quita (vuelve a "orange").
# Clave privada fuera del repo (copia de seguridad: guardar ese archivo en un sitio seguro; sin ella hay que firmar con otra).
VERIFICADO=${VERIFICADO:-0}; AVB="python3 $F/herramientas/avbtool.py"; LLAVE=${AVB_LLAVE:-/mnt/c/Users/usuario/.surfacedual/avb_key.pem}
DEBIAN_FRONTEND=noninteractive apt-get install -y -qq lz4 cpio dosfstools gdisk mtools qemu-utils grub-efi-arm64-bin attr erofs-utils >/dev/null
make -s -C $K/tools/bootconfig >/dev/null 2>&1 || true

# Ramdisk del emulador (base sin bootconfig) + fstab de primera etapa (el emulador lo pasa por device tree; Hyper-V es ACPI).
rm -rf $W/rd; mkdir -p $W/rd; cd $W/rd
lz4 -dc $S/F2/build/avd/initrd_whpx_base 2>/dev/null | cpio -id 2>/dev/null || true
# fstab completo para Hyper-V (sufijo propio "hyperv": el /vendor/etc/fstab.ranchu apunta a discos virtio del emulador).
# userdata con FBE v2 pero sin keydirectory/checkpoint/quota: exigen dm-default-key/dm-bow, que el kernel WSL no trae.
cat > fstab.hyperv <<'FSTAB'
system      /system      erofs ro  wait,logical,first_stage_mount
vendor      /vendor      erofs ro  wait,logical,first_stage_mount
product     /product     erofs ro  wait,logical,first_stage_mount
system_ext  /system_ext  erofs ro  wait,logical,first_stage_mount
/dev/block/by-name/sdgraficos  /vendor/lib64/wsl  erofs  ro  wait,first_stage_mount
/dev/block/by-name/metadata  /metadata  ext4  noatime,nosuid,nodev  wait,formattable,first_stage_mount
/dev/block/by-name/userdata  /data      ext4  noatime,nosuid,nodev  wait,check,formattable,latemount,fileencryption=aes-256-xts:aes-256-cts:v2,fsverity
# zram 75 % (antes 50 %): Android usa 2,9-3,8 GB de 4 GB; más swap comprimido (~2x) evita matar apps (29/11, sin medir aún)
/dev/block/zram0 none swap defaults zramsize=75%
FSTAB
if [ "$VERIFICADO" = 1 ]; then sed -i -E '/^(system|vendor|product|system_ext) |sdgraficos/s/first_stage_mount/first_stage_mount,avb/' fstab.hyperv; fi
# Imagen de producción: el ramdisk del emulador fuerza ro.debuggable=1 y ro.adb.secure=0 (force_debuggable, adb_debug.prop y
# setprop en init.ranchu.rc). shortcut: solo con PRODUCCION=1: probado 17/11, adbd queda "unauthorized" (no acepta la clave del
# PC de /adb_keys en una imagen no depurable); antes de usarlo hay que autorizar la clave en /data/misc/adb/adb_keys.
if [ "${PRODUCCION:-0}" = 1 ]; then
  rm -f force_debuggable adb_debug.prop
  sed -i '/setprop ro.debuggable 1/d; /setprop ro.force.debuggable 1/d; /setprop ro.adb.secure 0/d' init.ranchu.rc
  grep -cE 'debuggable|adb.secure' init.ranchu.rc | grep -qx 0
fi
find . | cpio -o -H newc 2>/dev/null | lz4 -l -9 > $W/ramdisk.lz4

# Vendor para Hyper-V: el de QEMU (/root/vsd/src, ya sin UWB ni radio: F4/plan_vendor_sd.md) monta /data en segunda etapa con
# "mount_all /vendor/etc/fstab.ranchu" (espera /dev/block/vdc). Se le pone nuestro fstab, conservando etiquetas SELinux.
V=$W/vendor_hv; rm -rf $V; cp -a /root/vsd/src $V
cp fstab.hyperv $V/etc/fstab.hyperv; setfattr -n security.selinux -v u:object_r:vendor_configs_file:s0 $V/etc/fstab.hyperv
sed -i 's|/vendor/etc/fstab.ranchu|/vendor/etc/fstab.hyperv|' $V/etc/init/hw/init.ranchu.rc
# Hyper-V no es QEMU: fuera ro.kernel.qemu=1 (en el dispositivo solo lo leen apps; el sistema usa ro.boot.qemu). cat conserva la etiqueta.
grep -vx 'ro.kernel.qemu=1' $V/build.prop > $W/bp.tmp; cat $W/bp.tmp > $V/build.prop
# Nuestro composer da fences de present válidas. Con vsync_reactor_ignore_present_fences=true (el de goldfish) SurfaceFlinger no
# apaga nunca el vsync del composer: 120 avisos/s en reposo, ~3,5 % de un núcleo entre composer y SF (medido 18/11).
grep -vx 'debug.sf.vsync_reactor_ignore_present_fences=true' $V/build.prop > $W/bp.tmp; cat $W/bp.tmp > $V/build.prop
# Shell en la consola serie (servicio "console" del init.rc de system; en imágenes user solo arranca con ro.debuggable=1).
# En producción no: es una shell para cualquier programa de Windows por la tubería COM (consola.ps1) y Android avisa "afecta
# el rendimiento" (visto 19/11).
# Sin PRODUCCION, el init.rc de system arranca la consola solo (on init && ro.debuggable=1) y SystemUI avisa "Se habilitó la consola
# en serie" (medido 3/12: ro.debuggable=1, init.svc.console=running). Por omisión se para en el mismo disparador (el .rc del vendor
# se lee después y su acción corre tras la de system); CONSOLA=1 al armar la deja para diagnóstico. F7/plan/notificaciones.md.
if [ "${PRODUCCION:-0}" != 1 ]; then
  if [ "${CONSOLA:-0}" = 1 ]; then printf '\non boot\n    start console\n' >> $V/etc/init/hw/init.ranchu.rc
  else printf '\non init && property:ro.debuggable=1\n    stop console\n' >> $V/etc/init/hw/init.ranchu.rc; fi
fi
# En Hyper-V la consola es el PL011 (ttyAMA0); sin etiqueta queda como "device" y SELinux niega abrirla.
echo '/dev/ttyAMA0                 u:object_r:console_device:s0' >> $V/etc/selinux/vendor_file_contexts
# /dev/dri (vgem, sin GPU): los nodos ya son gpu_device y la carpeta quedaba en "device"; cada app que crea un contexto de Mesa daba un
# avc al listarla. Misma etiqueta que Cuttlefish (device/google/cuttlefish, vendor/file_contexts). F7/plan/widevine_100.md (2/12).
echo '/dev/dri                     u:object_r:gpu_device:s0' >> $V/etc/selinux/vendor_file_contexts
# Discos de datos con su etiqueta (20/11): sin ella fsck (e2fsck) no podía abrir userdata ("Permission denied") y Android no se
# reparaba solo; tras muchos apagados sucios /data no montó ("Structure needs cleaning") y Android no arrancaba.
printf '/dev/block/by-name/userdata   u:object_r:userdata_block_device:s0
/dev/block/by-name/metadata   u:object_r:metadata_block_device:s0
' >> $V/etc/selinux/vendor_file_contexts
setfattr -n security.selinux -v u:object_r:vendor_configs_file:s0 $V/etc/selinux/vendor_file_contexts
# Mesa consulta vendor.mesa.* en cada proceso con GL; sin contexto propio (vendor_default_prop) las apps no pueden leerlas y
# libc escribía "Access denied finding property" (~20 líneas/s con apps abiertas, medido 17/11). Tipo y lectura: surfacedual.cil.
printf '\nvendor.mesa.                 u:object_r:vendor_mesa_prop:s0\nvendor.sd.gpu_cpu            u:object_r:vendor_mesa_prop:s0 exact string\nvendor.sd.gpu_force          u:object_r:vendor_mesa_prop:s0 exact string\nvendor.sd.vk                 u:object_r:vendor_mesa_prop:s0 exact string\n' >> $V/etc/selinux/vendor_property_contexts   # gpu_cpu/gpu_force/vk: sonda de GPU (28/11)
setfattr -n security.selinux -v u:object_r:vendor_configs_file:s0 $V/etc/selinux/vendor_property_contexts
setfattr -n security.selinux -v u:object_r:vendor_configs_file:s0 $V/etc/init/hw/init.ranchu.rc   # sed -i la borra
# HAL de sensores del emulador: exige la tubería de QEMU, cae en bucle y system_server espera al HAL declarado hasta
# que el Watchdog lo mata. Sin declarar, Android arranca sin sensores (los de la Surface irán por un HAL propio).
rm -f $V/etc/init/android.hardware.sensors-service-multihal.rc $V/etc/vintf/manifest/android.hardware.sensors-multihal.xml
# Sin funciones de Bluetooth: si no, la pila de BT de Android (sin HAL) cae en bucle y Rescue Party acaba restaurando
# de fábrica (medido: se perdieron apps instaladas). El BT real irá por el host.
rm -f $V/etc/permissions/android.hardware.bluetooth.xml $V/etc/permissions/android.hardware.bluetooth_le.xml
# Auricular (Earpiece) en la política de audio (issue #5 de BeShO-ShO, 25/11): la del emulador solo tenía altavoz y Meet
# registraba "getAvailableCommunicationDevices: no EARPIECE!" y no arrancaba el audio de la llamada. Sale por la misma salida
# principal que el altavoz (es el mismo audio de Windows). Se mantiene la etiqueta SELinux del archivo (sed -i la borra).
P=$V/etc/primary_audio_policy_configuration.xml
grep -q 'tagName="Earpiece"' $P || {
  sed -i 's|^        <item>Speaker</item>|&\n        <item>Earpiece</item>|' $P
  sed -i 's|^        <devicePort tagName="Speaker" type="AUDIO_DEVICE_OUT_SPEAKER" role="sink">|        <devicePort tagName="Earpiece" type="AUDIO_DEVICE_OUT_EARPIECE" role="sink">\n        </devicePort>\n&|' $P
  sed -i 's|^        <route type="mix" sink="Speaker"|        <route type="mix" sink="Earpiece"\n               sources="primary output"/>\n&|' $P
}
[ "$(grep -c 'Earpiece' $P)" = 3 ] || { echo "ERROR: no se pudo añadir el auricular a $P"; exit 1; }
setfattr -n security.selinux -v u:object_r:vendor_configs_file:s0 $P
# handheld_core_hardware.xml también la declaraba: con bluetooth_on=1 com.google.android.bluetooth abortaba ~7 veces en
# cada arranque (hci_ != nullptr, sin HAL; medido 17/11). La radio BT es de Windows; el audio de Android ya sale por él.
sed -i '/"android.hardware.bluetooth/d' $V/etc/permissions/handheld_core_hardware.xml; grep -c '"android.hardware.bluetooth' $V/etc/permissions/handheld_core_hardware.xml | grep -qx 0
# Sensores: también los declaraba (acelerómetro, giroscopio, barómetro, humedad...) sin HAL que los dé ("No Sensors on the
# device"): Android no debe anunciar hardware que no tiene. Volver a declararlos cuando exista el HAL de sensores de la Surface.
sed -i '/<feature name="android.hardware.sensor\./d' $V/etc/permissions/handheld_core_hardware.xml; grep -c '<feature name="android.hardware.sensor\.' $V/etc/permissions/handheld_core_hardware.xml | grep -qx 0
setfattr -n security.selinux -v u:object_r:vendor_configs_file:s0 $V/etc/permissions/handheld_core_hardware.xml
# Igual con Bluetooth y huella del emulador (abortan en bucle sin su hardware virtual); el BT real irá por el host.
rm -f $V/etc/init/bluetooth-service-default.rc $V/etc/vintf/manifest/bluetooth-service-default.xml \
      $V/etc/init/android.hardware.biometrics.fingerprint-service.ranchu.rc $V/etc/vintf/manifest/android.hardware.biometrics.fingerprint-service.ranchu.xml
# Solo del emulador: la cámara "ranchu" (tubería de QEMU; queda la emulada de google y cameraserver para la cámara futura)
# y bt_vhci_forwarder (puente virtio del HAL de BT, ya quitado). Procesos residentes que no hacen nada en Hyper-V.
rm -f $V/etc/init/android.hardware.camera.provider.ranchu.rc $V/etc/vintf/manifest/android.hardware.camera.provider.ranchu.xml
sed -i '/^service bt_vhci_forwarder /,/^\S/{/^\S/!d;/^service bt_vhci_forwarder /d}' $V/etc/init/hw/init.ranchu.rc; grep -c bt_vhci_forwarder $V/etc/init/hw/init.ranchu.rc | grep -qx 0
# Arranque en frío: sin dlkm_loader (lsmod vacío: ningún módulo en uso; los de /vendor/lib/modules son del kernel del emulador), sin modprobe de zram
# (zram va integrada, CONFIG_ZRAM=y) y sin goldfish-logcat (escribe en /dev/hvc1, que Hyper-V no tiene).
# Un servicio acaba en la siguiente línea sin sangría (sección nueva), no en la primera vacía: "/,/^$/" borraba hasta el final si faltaba.
sed -i -e '/^    start vendor.dlkm_loader$/d' -e '/^    exec u:r:modprobe:s0 -- .* zram.ko$/d' -e '/^service goldfish-logcat /,/^\S/{/^\S/!d;/^service goldfish-logcat /d}' $V/etc/init/hw/init.ranchu.rc
grep -cE '^    start vendor\.dlkm_loader$|zram\.ko$|goldfish-logcat' $V/etc/init/hw/init.ranchu.rc | grep -qx 0   # "! grep" no pararía con set -e
setfattr -n security.selinux -v u:object_r:vendor_configs_file:s0 $V/etc/init/hw/init.ranchu.rc
grep -q fstab.hyperv $V/etc/init/hw/init.ranchu.rc
# El composer propio también crea la pantalla táctil por /dev/uinput (uhid:uhid 0660): grupo uhid.
sed -i 's/^    group graphics drmrpc$/    group graphics drmrpc uhid/' $V/etc/init/hwc3.rc; grep -q "drmrpc uhid" $V/etc/init/hwc3.rc
setfattr -n security.selinux -v u:object_r:vendor_configs_file:s0 $V/etc/init/hwc3.rc
# Red: el adaptador sintético de Hyper-V (hv_netvsc) sale como eth0; Android solo lo gestiona (DHCP, validación) si el
# dispositivo declara Ethernet. La VM se conecta al "Default Switch" (NAT de Windows) en crear_vm.ps1.
printf '<?xml version="1.0" encoding="utf-8"?>\n<permissions>\n    <feature name="android.hardware.ethernet" />\n</permissions>\n' > $V/etc/permissions/android.hardware.ethernet.xml
setfattr -n security.selinux -v u:object_r:vendor_configs_file:s0 $V/etc/permissions/android.hardware.ethernet.xml
# Circle to Search: Quickstep (ContextualSearchInvoker) solo invoca si el dispositivo declara esta función (la de los Pixel).
printf '<?xml version="1.0" encoding="utf-8"?>\n<permissions>\n    <feature name="com.google.android.feature.CONTEXTUAL_SEARCH" />\n</permissions>\n' > $V/etc/permissions/surfacedual_circulo.xml
setfattr -n security.selinux -v u:object_r:vendor_configs_file:s0 $V/etc/permissions/surfacedual_circulo.xml
# Modo escritorio (F7/plan/modo_escritorio_diseno.md D1): ventanas libres de AOSP. Medido 3/12: la feature no estaba (pm has-feature
# = false) y las ventanas solo iban por el ajuste de depuración enable_freeform_support. Es el archivo estándar de AOSP (frameworks/native/data/etc).
printf '<?xml version="1.0" encoding="utf-8"?>\n<permissions>\n    <feature name="android.software.freeform_window_management" />\n</permissions>\n' > $V/etc/permissions/android.software.freeform_window_management.xml
setfattr -n security.selinux -v u:object_r:vendor_configs_file:s0 $V/etc/permissions/android.software.freeform_window_management.xml
# No anunciar lo que no respaldamos (18/11): KeyMint es por software (no hay almacén de claves por hardware) y no hay
# arranque verificado (veritymode disabled, estado orange). Declarar de menos es honesto. Revertir: borrar estas 3 líneas.
rm -f $V/etc/permissions/android.hardware.hardware_keystore_V4.xml
# Features del emulador sin nada detrás (F7/plan/features_reales.md, 2/12): huella (HAL quitado arriba), Wi-Fi Direct y Passpoint
# (virt_wifi solo es estación), context hub, Thread y reboot escrow (sin HAL ni radio) e identity_credential (promete hardware seguro; el HAL
# identity-default es de software). Se quedan wifi, gps y location (red de Android, ubicación) y sensores/cámara (HAL propios).
# Revertir (solo si una prueba demuestra que algo real necesita la feature): borrar esas 7 líneas de surfacedual_honesto.xml y este rm.
rm -f $V/etc/permissions/android.hardware.fingerprint.prebuilt.xml $V/etc/permissions/android.hardware.wifi.direct.xml $V/etc/permissions/android.hardware.wifi.passpoint.xml $V/etc/permissions/android.hardware.identity_credential.xml
# Vulkan (28/11, issue #8): sin VULKAN=1 no hay ICD y ro.hardware.vulkan=0, no se anuncia. Con VULKAN=1 (prueba, graficos.sh instala dozen)
# se anuncia Vulkan 1.2 (VK_MAKE_API_VERSION(0,1,2,0)=0x402000=4202496), level 0 y compute; deqp.level sigue fuera (dozen no es conformante).
rm -f $V/etc/permissions/android.hardware.vulkan.level.xml $V/etc/permissions/android.hardware.vulkan.version.xml $V/etc/permissions/android.hardware.vulkan.compute.xml $V/etc/permissions/android.software.vulkan.deqp.level.xml
if [ "${VULKAN:-1}" = 1 ]; then VKF='    <feature name="android.hardware.vulkan.level" version="0" />
    <feature name="android.hardware.vulkan.version" version="4202496" />
    <feature name="android.hardware.vulkan.compute" version="0" />
    <unavailable-feature name="android.software.vulkan.deqp.level" />'
else VKF='    <unavailable-feature name="android.hardware.vulkan.level" />
    <unavailable-feature name="android.hardware.vulkan.version" />
    <unavailable-feature name="android.hardware.vulkan.compute" />
    <unavailable-feature name="android.software.vulkan.deqp.level" />'; fi
printf '<?xml version="1.0" encoding="utf-8"?>
<permissions>
    <unavailable-feature name="android.hardware.hardware_keystore" />
    <unavailable-feature name="android.software.verified_boot" />
    <unavailable-feature name="android.hardware.fingerprint" />
    <unavailable-feature name="android.hardware.wifi.direct" />
    <unavailable-feature name="android.hardware.wifi.passpoint" />
    <unavailable-feature name="android.hardware.context_hub" />
    <unavailable-feature name="android.hardware.thread_network" />
    <unavailable-feature name="android.hardware.reboot_escrow" />
    <unavailable-feature name="android.hardware.identity_credential" />
%s
</permissions>
' "$VKF" > $V/etc/permissions/surfacedual_honesto.xml
setfattr -n security.selinux -v u:object_r:vendor_configs_file:s0 $V/etc/permissions/surfacedual_honesto.xml
# Modo compatible (gpu_cpu=1, sonda de GPU): sin Vulkan. vendor.sdgpu.rc (graficos.sh) monta con bind sobre surfacedual_honesto.xml
# honesto_<vendor.sd.vk>.xml antes de que arranque system_server: el normal (con Vulkan) o el de aquí abajo (sin él).
if [ "${VULKAN:-1}" = 1 ]; then
  mkdir -p $V/etc/sd; cp $V/etc/permissions/surfacedual_honesto.xml $V/etc/sd/honesto_surfacedual.xml
  sed -e 's|<feature name="android.hardware.vulkan.\([a-z]*\)" version="[0-9]*" />|<unavailable-feature name="android.hardware.vulkan.\1" />|' $V/etc/sd/honesto_surfacedual.xml > $V/etc/sd/honesto_0.xml
  ! grep -q 'name="android.hardware.vulkan.[a-z]*" version' $V/etc/sd/honesto_0.xml
  for f in $V/etc/sd $V/etc/sd/honesto_surfacedual.xml $V/etc/sd/honesto_0.xml; do setfattr -n security.selinux -v u:object_r:vendor_configs_file:s0 $f; done
fi
# Lápiz (dispositivo "SurfaceDual_Pen" del visor): pantalla táctil interna que gira con Android. Antes lo escribía el agente
# en /data/system/devices/idc al arrancar (root escribiendo datos del sistema); ahora va en la imagen, como los de QEMU.
printf 'device.internal = 1\ntouch.deviceType = touchScreen\n# El visor entrega coordenadas del panel físico (Windows no gira con Android delante): Android las gira con su\n# pantalla, igual que el táctil ("rot").\ntouch.orientationAware = 1\n' > $V/usr/idc/SurfaceDual_Pen.idc
setfattr -n security.selinux -v u:object_r:vendor_idc_file:s0 $V/usr/idc/SurfaceDual_Pen.idc
# El overlay de conectividad del emulador declara "eth0;11,12,14;;" (sin NOT_RESTRICTED=13): red restringida que nunca
# es la predeterminada. Sin él, Android usa sus valores por omisión (eth\d sin restricciones).
rm -f $V/overlay/goldfish_overlay_connectivity_google.apk
# Reglas SELinux propias (RutaA/fase4/sepolicy/*.cil) y política precompilada con ellas (G3, 30/11): sin ella init compilaba la
# política en cada arranque (357 ms, consola serie). Mismo secilc que init (el de system: bionic aarch64, corre en WSL ARM64),
# mismas entradas y opciones (system/core/init/selinux.cpp; -c 30 = su SEPOLICY_VERSION: da el tamaño exacto de /sys/fs/selinux/policy).
# Los .sha256 son los de system, system_ext y product de esta imagen: si no casan, init la ignora y compila como antes.
cat "$F"/sepolicy/*.cil >> $V/etc/selinux/vendor_sepolicy.cil
SP=$W/secilc; umount $SP/m 2>/dev/null || true   # un armado cortado pudo dejar system.img montado: rm -rf lo borraría por dentro
mountpoint -q $SP/m && { echo "ERROR: $SP/m sigue montado y no se pudo desmontar (rm -rf lo borraría por dentro). Desmóntelo (umount -l $SP/m) y vuelva a armar." >&2; exit 1; }
trap 'umount $SP/m 2>/dev/null || true' EXIT
rm -rf $SP; mkdir -p $SP/m $SP/in $SP/system/bin/bootstrap $SP/system/lib64/bootstrap
SUPER=$(( $(sgdisk -i 2 "$IMG/system.img" | awk '/First sector/{print $3}') * 512 ))
for p in system system_ext product; do
  mount -o loop,ro,$(python3 $F/lp_particiones.py "$IMG/system.img" $SUPER | awk -v n=$p '$1==n{print "offset=" $2 ",sizelimit=" $3}') "$IMG/system.img" $SP/m
  if [ $p = system ]; then cp -r $SP/m/system/etc/selinux $SP/in/system; cp $SP/m/system/bin/secilc $SP/system/bin/
    cp $SP/m/system/bin/bootstrap/linker64 $SP/system/bin/bootstrap/; cp $SP/m/system/lib64/bootstrap/lib{c,m,dl}.so $SP/system/lib64/bootstrap/
  else cp -r $SP/m/etc/selinux $SP/in/$p; fi
  umount $SP/m
done
VER=$(cat $V/etc/selinux/plat_sepolicy_vers.txt); GV=$(cat $V/etc/selinux/genfs_labels_version.txt)
cp $V/etc/selinux/plat_pub_versioned.cil $V/etc/selinux/vendor_sepolicy.cil $V/odm/etc/selinux/odm_sepolicy.cil $SP/in/
C="/in/system/plat_sepolicy.cil -m -M true -G -N -c 30 /in/system/mapping/$VER.cil -o /pol -f /fc"
for f in system/mapping/$VER.compat.cil system_ext/system_ext_sepolicy.cil system_ext/mapping/$VER.cil system_ext/mapping/$VER.compat.cil \
         product/product_sepolicy.cil product/mapping/$VER.cil plat_pub_versioned.cil vendor_sepolicy.cil odm_sepolicy.cil system/plat_sepolicy_genfs_$GV.cil; do
  [ ! -f $SP/in/$f ] || C="$C /in/$f"
done
chroot $SP /system/bin/secilc $C 2>$SP/err || { cat $SP/err; echo "ERROR: secilc no compiló la política SELinux (vendor_sepolicy.cil + sepolicy/*.cil)"; exit 1; }
cat $SP/pol > $V/etc/selinux/precompiled_sepolicy   # cat conserva la etiqueta del archivo del vendor
for p in plat:system system_ext:system_ext product:product; do
  cat $SP/in/${p#*:}/${p%:*}_sepolicy_and_mapping.sha256 > $V/etc/selinux/precompiled_sepolicy.${p%:*}_sepolicy_and_mapping.sha256
done
# Etiqueta explícita, la de sus vecinos: un .sha256 que no existía en el vendor nace sin xattr.
for f in $V/etc/selinux/precompiled_sepolicy*; do setfattr -n security.selinux -v "$(getfattr --absolute-names --only-values -n security.selinux $V/etc/selinux/plat_sepolicy_vers.txt)" $f; done
trap - EXIT; rm -rf $SP
# Video por software: el mapper sube cada cuadro YUV a su textura con D3D12 dentro de mediaswcodec, que corre con seccomp.
# Lo que le falta a su lista lo mide hal/gralloc/prueba_yuv seccomp (16/11: fcntl); mediaswcodec añade este archivo.
printf 'fcntl: 1\n' > $V/etc/seccomp_policy/mediaswcodec.policy
setfattr -n security.selinux -v u:object_r:vendor_configs_file:s0 $V/etc/seccomp_policy/mediaswcodec.policy
bash "$F/graficos.sh" $V $W/graficos.erofs   # Mesa d3d12 + D3D12 + UMD de Qualcomm (partición sdgraficos)
sd_paso camara "$F/hal/camara/compilar.sh" $V   # cámaras de Windows (HvCamara.exe, vsock 5007) en lugar de las emuladas
sd_paso sensores "$F/hal/sensores/compilar.sh" $V   # sensores reales de la Surface (HvSensores.exe, vsock 5009)
bash "$F/carpetas/instalar.sh" $V   # carpetas de Windows en /data/media/0 por 9P (HvCarpetas.exe, vsock 5008)
# Identidad real (pedido del usuario 25/11: integración nativa, no simulada): ro.hardware=surfacedual (bootconfig, abajo) en
# vez de "ranchu", el nombre del emulador. Con "ranchu" la app de Meet se creía en un emulador y usaba un motor de voz falso
# (llamadas sin sonido ni micrófono, issue #5; leído en su código: Build.HARDWARE == goldfish/ranchu/cutf_cvm/starfish).
# "surfacedual" y no "qcom": la GPU va por D3D12, no por el BSP Android de Qualcomm (Codex, Gemini). init carga
# /vendor/etc/init/hw/init.${ro.hardware}.rc (se renombra) y la zram usaba fstab.${ro.hardware} (ahora fstab.hyperv: zram al 75 %, el fstab.ranchu del emulador daba 50 %).
sed -i 's|swapon_all /vendor/etc/fstab.${ro.hardware}|swapon_all /vendor/etc/fstab.hyperv|' $V/etc/init/hw/init.ranchu.rc
grep -q 'swapon_all /vendor/etc/fstab.hyperv' $V/etc/init/hw/init.ranchu.rc || { echo "ERROR: swapon_all no encontrado"; exit 1; }
mv $V/etc/init/hw/init.ranchu.rc $V/etc/init/hw/init.surfacedual.rc
setfattr -n security.selinux -v u:object_r:vendor_configs_file:s0 $V/etc/init/hw/init.surfacedual.rc
# Chip real de esta Surface, leído de Windows (X1E80100, X1P64100...): el vendor del emulador decía AOSP/ranchu. Sin lectura
# válida se deja como estaba (nada inventado). cat conserva la etiqueta SELinux de build.prop.
# Modelos: X1E80100, X1P64100, X1-26-100, X2... (Gemini). Desde /mnt/c y con tiempo límite: el interop de WSL es lento a veces.
# 28/11 (issue #9): el instalador ya lee el chip en Windows y lo pasa en SOC_WINDOWS (validado: va a sed); la lectura por interop queda de respaldo.
SOC=$(printf '%s' "$SOC_WINDOWS" | grep -xE 'X[0-9][A-Z0-9-]*[0-9]' | head -1)
[ -n "$SOC" ] || SOC=$(cd /mnt/c && timeout 30 powershell.exe -NoProfile -Command '(Get-CimInstance Win32_Processor).Name' 2>/dev/null | grep -oE 'X[0-9][A-Z0-9-]*[0-9]' | head -1)
if [ -n "$SOC" ]; then
  sed -e 's/^ro.soc.manufacturer=.*/ro.soc.manufacturer=Qualcomm/' -e "s/^ro.soc.model=.*/ro.soc.model=$SOC/" $V/build.prop > $W/build.prop
  cat $W/build.prop > $V/build.prop
  grep -qx "ro.soc.model=$SOC" $V/build.prop && grep -qx "ro.soc.manufacturer=Qualcomm" $V/build.prop || { echo "ERROR: ro.soc.*"; exit 1; }
else echo "aviso: no se pudo leer el modelo del procesador en Windows; ro.soc.* queda como en el vendor"; fi
mkfs.erofs -zlz4hc,12 -b4096 -C16384 -T1230768000 -Ufa639d88-7274-5c53-a140-a3d0858c0e11 --mount-point=/vendor $W/vendor_hv.erofs $V >/dev/null
VO=734003200; VMAX=68796416; [ $(stat -c %s $W/vendor_hv.erofs) -le $VMAX ] || { echo "vendor_hv no cabe"; exit 1; }   # offset y hueco de vendor en super
# Árbol de hash de dm-verity al final de la partición (siempre: sin "avb" en el fstab nadie lo lee).
$AVB add_hashtree_footer --image $W/vendor_hv.erofs --partition_name vendor --partition_size $VMAX --hash_algorithm sha256 --do_not_generate_fec

# bootconfig: el del emulador (F2/bootconfig.py) cambiando boot_devices (PCIe de QEMU) por el PARTUUID de super.
python3 - "$S/F2/bootconfig.py" > $W/bootconfig.txt <<'PY'
import os, re, subprocess, sys
src = open(sys.argv[1], encoding='utf-8').read()
pares = dict(re.findall(r"'([a-z0-9_.]+)':\s*'([^']*)'", src))
pares.pop('boot_devices', None)
pares.pop('selinux', None)   # imagen user: init lo ignora y SELinux queda en enforcing (medido 17/11); no aparentar otra cosa
if os.environ.get('SD_GPU') in ('cpu', 'gpu', 'probar'): pares['sd_gpu'] = os.environ['SD_GPU']   # 28/11: fuerza el modo de GPU (sonda); probar = el Snapdragon X2 también prueba; sin esto la sonda decide
pares.update({'boot_part_uuid': '58f96366-3c87-4bc2-add4-e423a556e2fd', 'fstab_suffix': 'hyperv', 'hardware': 'surfacedual',
              'verifiedbootstate': 'orange', 'console': 'ttyAMA0',
              'debug.sf.nobootanimation': '1'})   # sin animación: init.surfacedual.rc copia ro.boot.* a debug.sf.nobootanimation (lo que lee SurfaceFlinger)
# Número de serie: el REAL de la Surface donde se instala (Win32_BIOS, usuario 18/11), leído en cada armado; nunca va al repo
# (solo /opt/fase4). Sin serie válido (BIOS vacía, "To be filled", ceros) queda el ya guardado o uno propio SD+12 hex.
sn = '/opt/fase4/serialno'
try: real = subprocess.run(['powershell.exe', '-NoProfile', '-Command', '(Get-CimInstance Win32_BIOS).SerialNumber'], capture_output=True, text=True, timeout=60).stdout.strip()
except Exception: real = ''
VALIDO = r'[0-9A-Za-z]{6,20}'   # el de la Surface Pro 11: 14 alfanuméricos; solo letras y cifras (va entre comillas al bootconfig y a adb)
def valido(v): return bool(re.fullmatch(VALIDO, v)) and len(set(v)) > 1   # descarta "To be filled...", vacío y "000000"
guardado = open(sn).read().strip() if os.path.exists(sn) else ''
serie = real if valido(real) else guardado if valido(guardado) else 'SD' + os.urandom(6).hex().upper()
if serie != guardado:   # solo root lo lee (0600); temporal + replace: un corte no deja el archivo vacío
    fd = os.open(sn + '.tmp', os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600); os.write(fd, serie.encode()); os.fsync(fd); os.close(fd); os.replace(sn + '.tmp', sn)
os.chmod(sn, 0o600); pares['serialno'] = serie
pares['qemu.adb.pubkey'] = open(os.path.expanduser('~/.android/adbkey.pub')).read().strip()   # en bootconfig.py es variable, no literal
for k, v in sorted(pares.items()):
    if '{' in v or '}' in v: continue   # valores calculados en tiempo de ejecución en bootconfig.py
    print(f'androidboot.{k} = "{v}"')
PY
cp $W/ramdisk.lz4 $W/ramdisk-bc.img; $K/tools/bootconfig/bootconfig -a $W/bootconfig.txt $W/ramdisk-bc.img
wc -l $W/bootconfig.txt

# Disco de arranque: GRUB + kernel + ramdisk con bootconfig.
D=$W/disco; rm -rf $D; mkdir -p $D; dd if=/dev/zero of=$D/arranque.raw bs=1M count=256 status=none
P=$(( $(stat -c %s $D/arranque.raw) / 512 - 34 - 2048 )); sgdisk -n 1:2048:$((2048 + P - 1)) -t 1:ef00 $D/arranque.raw >/dev/null
mkfs.vfat -F 32 -C $D/efi.img $((P / 2)) >/dev/null; export MTOOLS_SKIP_CHECK=1
# loglevel=1: el kernel solo escribe en la consola serie pánicos/alertas. Con loglevel=5 su hilo pr/ttyAMA-1 gastaba 3-9 % de
# un núcleo en reposo (cada carácter del PL011 es una salida al hipervisor; medido 17/11); dmesg/logcat lo siguen teniendo
# todo y la shell de la consola (servicio console) sigue igual. Para depurar el arranque por la serie: loglevel=5 (o 7).
# Historia: con Yama en 1 Netflix no podía hacer ptrace a su app y se cerraba; iba sysctl.kernel.yama.ptrace_scope=0, hoy sobra (kernel_android.sh lo quita: sin /proc/sys/kernel/yama).
# rcupdate.rcu_expedited=1 (ronda 4, 30/11): los synchronize_rcu del arranque no esperan un periodo de gracia normal (con HZ 100,
# decenas de ms cada uno): pantalla usable -2,4 s (14,23 -> 11,76 s, mediana de 15+15 arranques). surfacedual.rc lo apaga al terminar.
# hv_utils.timesync_implicit=1 (R2): el reloj de Android se para con la VM en pausa y Hyper-V no manda la orden de sincronizar al
# reanudar (drivers/hv/hv_util.c: "the sync flag may not always be sent on resume"); así la muestra de hora siguiente (cada ~5 s)
# lo pone en hora si va 5 s o más atrasado. Sin código en Windows ni despertares nuevos.
cat > $D/grub.cfg <<'CFG'
serial --unit=0 --speed=115200
terminal_input serial console
terminal_output serial console
set timeout=0
search --no-floppy --file --set=root /Image
linux /Image console=ttyAMA0,115200 rdinit=/init.stock bootconfig loglevel=1 printk.devkmsg=on hv_utils.timesync_implicit=1 rcupdate.rcu_expedited=1
initrd /ramdisk.img
boot
CFG
if [ -n "${LOGLEVEL:-}" ]; then sed -i "s/ loglevel=1 / loglevel=$LOGLEVEL /" $D/grub.cfg; fi   # depurar: LOGLEVEL=7 al armar
grub-mkstandalone -O arm64-efi -o $D/BOOTAA64.EFI --modules="part_gpt fat linux serial terminal echo search search_fs_file" "boot/grub/grub.cfg=$D/grub.cfg"
mmd -i $D/efi.img ::/EFI ::/EFI/BOOT; mcopy -i $D/efi.img $D/BOOTAA64.EFI ::/EFI/BOOT/BOOTAA64.EFI
mcopy -i $D/efi.img "$F/Image-android" ::/Image; mcopy -i $D/efi.img $W/ramdisk-bc.img ::/ramdisk.img
dd if=$D/efi.img of=$D/arranque.raw bs=512 seek=2048 conv=notrunc status=none
[ ! -f "$F/arranque.vhdx" ] || cp -f "$F/arranque.vhdx" "$F/arranque.vhdx.anterior"   # el anterior, hasta que actualizar.ps1 vea arrancar a Android (Gemini)
qemu-img convert -f raw -O vhdx -o subformat=dynamic $D/arranque.raw "$F/arranque.vhdx"
# Disco de Android: vbmeta + super (mismo PARTUUID que en el emulador) + metadata + userdata nuevos (sin cifrar: prueba).
# El crudo se guarda en /opt (ext4 de WSL): copiar super desde /mnt/c tarda ~15 min; después solo se reescriben vendor y datos.
A=$W/android.raw
if [ ! -f $A ]; then
  read S1 E1 <<<"$(sgdisk -i 1 "$IMG/system.img" | awk '/First sector/{f=$3} /Last sector/{l=$3} END{print f, l}')"
  read S2 E2 <<<"$(sgdisk -i 2 "$IMG/system.img" | awk '/First sector/{f=$3} /Last sector/{l=$3} END{print f, l}')"
  U2=$(sgdisk -i 2 "$IMG/system.img" | awk '/unique GUID/{print $4}')
  N1=$((E1 - S1 + 1)); N2=$((E2 - S2 + 1)); MD=$((16 * 2048)); UD=$((256 * 1024 * 2048)); GD=$((512 * 2048))
  TOT=$((2048 + N1 + N2 + MD + UD + GD + 2048)); truncate -s $((TOT * 512)) $A.tmp
  sgdisk -n 1:2048:+$N1 -c 1:vbmeta -n 2:0:+$N2 -c 2:super -u 2:$U2 -n 3:0:+$MD -c 3:metadata -n 4:0:+$UD -c 4:userdata -n 5:0:+$GD -c 5:sdgraficos $A.tmp >/dev/null
  dd if="$IMG/system.img" of=$A.tmp bs=512 skip=$S1 seek=2048 count=$N1 conv=notrunc,sparse status=none
  S2N=$(sgdisk -i 2 $A.tmp | awk '/First sector/{print $3}'); dd if="$IMG/system.img" of=$A.tmp bs=1M iflag=skip_bytes,count_bytes oflag=seek_bytes skip=$((S2 * 512)) seek=$((S2N * 512)) count=$((N2 * 512)) conv=notrunc,sparse status=none
  [ $S2N -eq $S2 ] || { echo "super cambió de offset"; exit 1; }   # VO cuenta desde el inicio del disco
  mv $A.tmp $A; rm -f $W/datos_ok   # disco nuevo: datos de fábrica
fi
[ "$(dd if=$A bs=1 skip=$((VO + 1024)) count=4 status=none | od -An -tx4 | tr -d ' ')" = e0f5e1e2 ] || { echo "no hay erofs en VO"; exit 1; }
dd if=/dev/zero of=$A bs=4096 seek=$((VO / 4096)) count=$((VMAX / 4096)) conv=notrunc status=none
dd if=$W/vendor_hv.erofs of=$A bs=4096 seek=$((VO / 4096)) conv=notrunc status=none
# system_ext con un .rc del lado del sistema (vendor_init no puede fijar propiedades del sistema): adb por vsock.
# Antes también forzaba sys.use_memfd=true porque el kernel no tenía ashmem; desde que el kernel lleva ashmem
# (RutaA/fase4/kernel_ashmem) ya no hace falta: con memfd sin memfd_class se rompían las colas FMQ del audio.
# Offsets de super: RutaA/fase4/lp_particiones.py. Se genera una vez (caché en $W).
SO=803209216; SMAX=142467072
SEV=65   # subir al cambiar surfacedual.rc, surfacedual_agente.dex o el overlay: obliga a regenerar la caché
[ "$(cat $W/system_ext_hv.version 2>/dev/null)" = $SEV ] || rm -f $W/system_ext_hv.erofs
if [ ! -f $W/system_ext_hv.erofs ]; then
  dd if=$A of=/tmp/se.erofs bs=1M iflag=skip_bytes,count_bytes skip=$SO count=$SMAX status=none
  # loop + cp -a conserva los xattrs (etiquetas SELinux); fsck.erofs 1.7 --extract no.
  rm -rf /tmp/se /tmp/se_mnt; mkdir -p /tmp/se_mnt; mount -o loop,ro /tmp/se.erofs /tmp/se_mnt; cp -a /tmp/se_mnt /tmp/se; umount /tmp/se_mnt
  # Apps solo del emulador: MultiDisplayProvider reintentaba cada 2 s una tubería goldfish (~100 MB), radio y satélite sin
  # módem (F7/plan/sobrantes_propuesta.md). Las de /system y /product siguen, deshabilitadas con pm disable-user (persiste en /data).
  rm -rf /tmp/se/priv-app/MultiDisplayProvider /tmp/se/priv-app/EmulatorRadioConfig /tmp/se/priv-app/CFSatelliteService
  # + adb por vsock (en Hyper-V no hay red de emulador): el host llega con AF_HYPERV (RutaA/fase4/host).
  # Rescue Party desactivado: ante caídas en bucle restaura de fábrica (mejor ver y arreglar la causa).
  # Ventanas del modo escritorio al 60 % de la pantalla (1728x1152 px; AOSP 72 %): system_server y Shell leen la propiedad al cargar su clase
  # (DesktopModeBoundsCalculator, DesktopModeUtils): en early-init, antes de zygote; si alguien guarda otro valor, load_persist_props lo repone después. No hay config_* (F7/plan/escritorio_112_tandaCD.md, S1).
  # Ajustes en dos paneles (0.f): Settings solo parte la pantalla con persist.settings.large_screen_opt.enabled
  # (ActivityEmbeddingUtils.SHOULD_ENABLE_LARGE_SCREEN_OPTIMIZATION, AOSP main; medido 16/11: isSettingsSplitSupported = false).
  # Memoria (29/11): swappiness 100 y page-cluster 0 (norma con zram: leer 1 página, sin lectura anticipada de swap); lmkd con el umbral PSI parcial de equipos de poca RAM (200 ms; AOSP lmkd.cpp: 70 normal, 200 low-ram).
  # wake_lock: dormido (doble toque en el launcher) el kernel entraba en suspensión y ya no despertaba con nada (ni toque,
  # ni adb, ni pausa/reanudar: medido 16/11) y el usuario veía negro. La batería la ahorra la pausa de la VM (VisorVM al ocultarse).
  # prime_shader_cache 0: SurfaceFlinger precompilaba sus shaders en el hilo RenderEngine (9,6 s en d3d12, medido con ftrace
  # 16/11); su primer cuadro esperaba detrás y system_server se quedaba ~9,3 s en WaitForDisplay (getBootDisplayModeSupport).
  # adb_keys = la clave del PC (qemu.adb.pubkey del bootconfig), escrita aquí en cada arranque. Antes se borraba y se dejaba que
  # init.adb-setup.ranchu.sh (vendor, servicio asíncrono) la copiara: carrera, a veces la copiaba antes del borrado y PRODUCCION=1
  # quedaba "unauthorized" (19/11, 1 de 2). El script del vendor solo copia si falta el archivo: ya no hace nada. Antes: quedó
  # vacío cuando la clave no llegaba al bootconfig; sin él PRODUCCION=1 da "unauthorized". Aquí (dominio init, antes que el
  # post-fs-data del vendor); desde el .rc del vendor no puede (vendor_init: denegado).
  # rcu_expedited 0 al acabar el arranque: el modo expedito (rcupdate.rcu_expedited=1) interrumpe a todos los núcleos en cada periodo de gracia; en uso gasta batería.
  # Respaldo a los 90 s por si boot_completed no llega: surfacedual_rcu duerme y al pararse init lo escribe (shell y su transición desde init son los del servicio console de AOSP: sin reglas nuevas).
  # Agente con grupo shell: escribe sus temporales en /data/local/tmp (shell:shell 0771) sin CAP_DAC_OVERRIDE (SELinux 17/11).
  printf 'on early-init\n    setprop persist.sys.disable_rescue true\n    setprop persist.wm.debug.desktop_mode_initial_bounds_scale 60\n    setprop ro.lmk.psi_partial_stall_ms 200\n    setprop service.sf.prime_shader_cache 0\n\non boot\n    setprop persist.traced.enable 0\n    stop traced_probes\n    stop traced\n    write /sys/power/wake_lock surfacedual\n    write /proc/sys/vm/swappiness 100\n    write /proc/sys/vm/page-cluster 0\n    start surfacedual_rcu\n    setprop persist.settings.large_screen_opt.enabled true\n    setprop service.adb.listen_addrs vsock:5555\n    start adbd\n\nservice surfacedual_agente /system/bin/app_process /system_ext/framework Agente --escuchar 4449\n    class main\n    user root\n    group root shell\n    disabled\n    seclabel u:r:surfacedual_agente:s0\n    setenv CLASSPATH /system_ext/framework/surfacedual_agente.dex\n\non property:sys.boot_completed=1\n    start surfacedual_agente\n    write /sys/kernel/rcu_expedited 0\n    stop surfacedual_rcu\n\nservice surfacedual_rcu /system/bin/sh -c "sleep 90"\n    user shell\n    group shell\n    seclabel u:r:shell:s0\n    oneshot\n    disabled\n\non property:init.svc.surfacedual_rcu=stopped\n    write /sys/kernel/rcu_expedited 0\n\non post-fs-data\n    mkdir /data/misc/adb 02750 system shell\n    write /data/misc/adb/adb_keys ${ro.boot.qemu.adb.pubkey}\n    chown system shell /data/misc/adb/adb_keys\n    chmod 0640 /data/misc/adb/adb_keys\n' > /tmp/se/etc/init/surfacedual.rc
  # GWP_ASAN=1 (imagen de pruebas): GWP-ASan de bionic muestrea TODAS las asignaciones de este proceso (guarda páginas): el
  # tombstone de una escritura fuera de límites / uso tras liberar dice quién fue, no solo quién liberó. Propiedades de
  # libc (bionic gwp_asan_wrappers): sample_rate.<proceso>, process_sampling.<proceso>, max_allocs.<proceso>. Va antes del setfattr (sed -i recrea el archivo).
  if [ "${GWP_ASAN:-0}" = 1 ]; then
    G=libc.debug.gwp_asan; PROC=${GWP_PROC:-com.futuremark.dmandroid.application}
    sed -i "/setprop service.sf.prime_shader_cache 0/a\    setprop $G.sample_rate.$PROC 1\n    setprop $G.process_sampling.$PROC 1\n    setprop $G.max_allocs.$PROC 1024" /tmp/se/etc/init/surfacedual.rc
    grep -q "$G.sample_rate.$PROC 1" /tmp/se/etc/init/surfacedual.rc
  fi
  setfattr -n security.selinux -v "$(getfattr --absolute-names --only-values -n security.selinux "$(ls /tmp/se/etc/init/*.rc | head -1)")" /tmp/se/etc/init/surfacedual.rc
  # Overlay propio del framework (RutaA/fase4/overlay: 120 Hz, Circle to Search; compilar antes con overlay/compilar.sh).
  # En system_ext y no en vendor: los RRO de product (el autogenerado del emulador) mandan sobre los de vendor y vaciaban
  # config_defaultContextualSearchPackageName; system_ext es la última partición en el orden de overlays.
  mkdir -p /tmp/se/overlay /tmp/se/framework
  install -m 0644 "$F/overlay/SurfaceDualFramework.apk" /tmp/se/overlay/SurfaceDualFramework.apk
  setfattr -n security.selinux -v u:object_r:system_file:s0 /tmp/se/overlay /tmp/se/overlay/SurfaceDualFramework.apk
  # RRO de SystemUI (1.1.2, punto 5): botones de la barra de título con los glifos de Windows 11. Estático: siempre puesto; "cmd overlay" no lo quita.
  install -m 0644 "$F/overlay/SurfaceDualSystemUI.apk" /tmp/se/overlay/SurfaceDualSystemUI.apk
  setfattr -n security.selinux -v u:object_r:system_file:s0 /tmp/se/overlay/SurfaceDualSystemUI.apk
  # Sondas de la reserva de 48 dp del modo escritorio (overlay/sondas, §14.1 del diseño): mutables y desactivadas de fábrica
  # (OverlayConfig de AOSP: sin entrada en config.xml, una mutable arranca apagada); solo actúan con `cmd overlay enable`.
  for o in "$F"/overlay/sondas/*.apk; do o=$(basename "$o" .apk); install -m 0644 "$F/overlay/sondas/$o.apk" /tmp/se/overlay/SurfaceDualSonda_$o.apk
    setfattr -n security.selinux -v u:object_r:system_file:s0 /tmp/se/overlay/SurfaceDualSonda_$o.apk; done
  install -m 0644 "$S/F3/agente/agente.dex" /tmp/se/framework/surfacedual_agente.dex
  setfattr -n security.selinux -v "$(getfattr --absolute-names --only-values -n security.selinux "$(ls /tmp/se/etc/init/*.rc | head -1)")" /tmp/se/framework/surfacedual_agente.dex
  mkfs.erofs -zlz4hc,12 -b4096 -C16384 -T1230768000 -Ubb98928d-2e92-54eb-9c0c-62d81631b302 --mount-point=/system_ext $W/system_ext_hv.erofs /tmp/se >/dev/null
  [ $(stat -c %s $W/system_ext_hv.erofs) -le $SMAX ] || { rm $W/system_ext_hv.erofs; echo "system_ext_hv no cabe"; exit 1; }
  echo $SEV > $W/system_ext_hv.version
fi
$AVB add_hashtree_footer --image $W/system_ext_hv.erofs --partition_name system_ext --partition_size $SMAX --hash_algorithm sha256 --do_not_generate_fec
dd if=/dev/zero of=$A bs=4096 seek=$((SO / 4096)) count=$((SMAX / 4096)) conv=notrunc status=none
dd if=$W/system_ext_hv.erofs of=$A bs=4096 seek=$((SO / 4096)) conv=notrunc status=none
# Teléfono y Mensajes fuera de la imagen (E19, pedido del usuario 17/11): sin módem no sirven; antes solo pm disable-user.
# product se rehace una vez (caché por PEV) quitando sus dos carpetas; lo demás queda igual (loop + cp -a conserva etiquetas).
PO=945815552; PMAX=1691279360
PEV=7   # subir al cambiar lo que se quita de product o la identidad
[ "$(cat $W/product_hv.version 2>/dev/null)" = $PEV ] || rm -f $W/product_hv.erofs
if [ ! -f $W/product_hv.erofs ]; then
  dd if=$A of=/tmp/pr.erofs bs=1M iflag=skip_bytes,count_bytes skip=$PO count=$PMAX status=none
  rm -rf /tmp/pr /tmp/pr_mnt; mkdir -p /tmp/pr_mnt; mount -o loop,ro /tmp/pr.erofs /tmp/pr_mnt; cp -a /tmp/pr_mnt /tmp/pr; umount /tmp/pr_mnt; rm -f /tmp/pr.erofs
  rm -rf /tmp/pr/priv-app/GoogleDialer /tmp/pr/priv-app/PrebuiltBugle
  # Animación de arranque de Google fuera (30/11): la intro es la del Visor (debug.sf.nobootanimation=1); A/B 5+5 arranques: 1,24 s más lenta.
  rm -f /tmp/pr/media/bootanimation.zip /tmp/pr/media/bootanimation-dark.zip
  # Identidad: la de la imagen (sdk_gphone64_arm64/emu64a, el emulador de Google que ES este sistema), sin cambiarla.
  # Circle to Search: con ella abre de forma estable; con marca/modelo/huella "SurfaceDual" la app de Google lo cerraba al
  # instante (medido 18/11, F7/plan/cts_notas.md; la comprobación interna de Google no se conoce). El nombre "Surface Dual" se ve por Ajustes (settings global device_name).
  # Solo se cambia characteristics=tablet ("emulator" hacía decir a Ajustes "dispositivo emulado"). Se quita el bloque anterior.
  BP=/tmp/pr/etc/build.prop; sed -n '/^# SurfaceDual identidad/q;p' $BP > /tmp/bp.pr; cat /tmp/bp.pr > $BP
  printf '# SurfaceDual identidad\nro.build.characteristics=tablet\n' >> $BP
  mkfs.erofs -zlz4hc -b4096 -T1230768000 --mount-point=/product $W/product_hv.erofs /tmp/pr >/dev/null; rm -rf /tmp/pr
  [ $(stat -c %s $W/product_hv.erofs) -le $PMAX ] || { rm $W/product_hv.erofs; echo "product_hv no cabe"; exit 1; }
  echo $PEV > $W/product_hv.version
fi
PZ=$(stat -c %s $W/product_hv.erofs)
dd if=$W/product_hv.erofs of=$A bs=4096 seek=$((PO / 4096)) conv=notrunc status=none
dd if=/dev/zero of=$A bs=4096 seek=$(((PO + PZ) / 4096)) count=$(((PMAX - PZ) / 4096)) conv=notrunc status=none
# Datos de Android (metadata + userdata): se conservan entre armados; de fábrica solo con disco nuevo o FABRICA=1.
# encrypt/verity: FBE y fs-verity (sin "encrypt", vold falla con EOPNOTSUPP y reinicia).
# Con android.vhdx en uso nunca de fábrica sin FABRICA=1: un crudo nuevo (o sin datos_ok) se rellena con sus datos (revisión Codex 20/11).
if { [ ! -f $W/datos_ok ] && [ ! -f "$F/android.vhdx" ]; } || [ "${FABRICA:-0}" = 1 ]; then
  L=$(losetup -Pf --show $A); mkfs.ext4 -q -F -L metadata ${L}p3; mkfs.ext4 -q -F -O encrypt,verity,stable_inodes -L userdata ${L}p4; losetup -d $L
  touch $W/datos_ok
elif [ -f "$F/android.vhdx" ]; then
  # Android escribe en android.vhdx, no en el crudo: antes de regenerarlo se copian de vuelta metadata y userdata
  # (si no, cada armado devolvía los datos al estado de fábrica: medido, se perdían las apps instaladas).
  qemu-img convert -f vhdx -O raw "$F/android.vhdx" $W/actual.raw
  for p in 3 4; do
    read P0 P1 <<<"$(sgdisk -i $p $A | awk '/First sector/{f=$3} /Last sector/{l=$3} END{print f, l}')"
    read Q0 Q1 <<<"$(sgdisk -i $p $W/actual.raw | awk '/First sector/{f=$3} /Last sector/{l=$3} END{print f, l}')"
    # Mismo inicio y la del disco en uso no mayor (si no, la copia mezclaría datos de otra partición): se para sin tocar
    # nada. Puede ser menor si el crudo ya se amplió (userdata 256 GiB) y el armado anterior se cortó antes de convertir.
    [ "$Q0" = "$P0" ] && [ "$Q1" -le "$P1" ] ||
      { echo "ERROR: la partición $p cambió de lugar; datos sin copiar (android.vhdx intacto; FABRICA=1 empieza de cero)"; exit 1; }
    # Vaciar antes la región: con conv=sparse, dd no escribe los bloques a cero y quedarían restos viejos.
    fallocate --punch-hole --keep-size -o $((P0 * 512)) -l $(((P1 - P0 + 1) * 512)) $A
    dd if=$W/actual.raw of=$A bs=1M iflag=skip_bytes,count_bytes oflag=seek_bytes skip=$((P0 * 512)) seek=$((P0 * 512)) \
       count=$(((Q1 - Q0 + 1) * 512)) conv=notrunc,sparse status=none
  done
  rm -f $W/actual.raw
fi
# userdata de 256 GiB (pedido 16/11: películas y manga; antes 32). Se amplía en sitio y conserva los datos: p4 mantiene
# inicio y GUID, sdgraficos (p5) se recrea detrás (su contenido se escribe abajo en cada armado) y resize2fs agranda el
# ext4 fuera de línea (FBE cifra archivos, no bloques: inodos y claves no cambian). Plan revisado con Kimi (F7/plan/almacen_a.md).
UDN=$((256 * 1024 * 2048)); GD=$((512 * 2048))
read U0 U1 <<<"$(sgdisk -i 4 $A | awk '/First sector/{f=$3} /Last sector/{l=$3} END{print f, l}')"
if [ $((U1 - U0 + 1)) -lt $UDN ]; then
  G4=$(sgdisk -i 4 $A | awk '/unique GUID/{print $4}'); G5=$(sgdisk -i 5 $A | awk '/unique GUID/{print $4}')
  truncate -s $(((U0 + UDN + GD + 2048 + 34) * 512)) $A
  sgdisk -e -d 5 -d 4 -n 4:$U0:+$UDN -t 4:8300 -c 4:userdata -u 4:$G4 -n 5:0:+$GD -t 5:8300 -c 5:sdgraficos -u 5:$G5 $A >/dev/null
fi
# ext4 al tamaño de la partición (también si un armado anterior se cortó entre el particionado y resize2fs).
L=$(losetup -Pf --show $A)
FS=$(dumpe2fs -h ${L}p4 2>/dev/null | awk -F: '/^Block count/{c=$2} /^Block size/{s=$2} END{print c * s}')
if [ "${FS:-0}" -lt $(( $(blockdev --getsize64 ${L}p4) - 1048576 )) ]; then
  R=0; R2=9; e2fsck -fp ${L}p4 || R=$?   # 1 = errores menores corregidos (normal tras apagar la VM); con set -e hace falta ||
  if [ $R -le 1 ]; then R2=0; resize2fs ${L}p4 >/dev/null 2>&1 || R2=$?; fi
  [ $R -le 1 ] && [ $R2 -eq 0 ] || { losetup -d $L; echo "ERROR: e2fsck=$R resize2fs=$R2 en userdata (android.vhdx sin tocar)"; exit 1; }
fi
# fast_commit (18/11): un fsync que cambia el tamaño del archivo (WAL de SQLite, descargas) escribía 3 bloques en serie (datos +
# diario + commit: 741 us por operación); con el commit rápido, 2. Lo soportan el kernel (5.10+) y el e2fsck de Android (1.47).
# Revertir: tune2fs -O ^fast_commit sobre la partición (con la VM apagada).
if ! dumpe2fs -h ${L}p4 2>/dev/null | grep -q fast_commit; then
  R=0; e2fsck -fp ${L}p4 >/dev/null || R=$?
  [ $R -le 1 ] && tune2fs -O fast_commit ${L}p4 >/dev/null || { losetup -d $L; echo "ERROR: fast_commit (e2fsck=$R); android.vhdx sin tocar"; exit 1; }
fi
losetup -d $L
# sdgraficos (después de ampliar: su posición puede haber cambiado)
read G5 E5 <<<"$(sgdisk -i 5 $A | awk '/First sector/{f=$3} /Last sector/{l=$3} END{print f, l}')"
[ $(stat -c %s $W/graficos.erofs) -le $(((E5 - G5 + 1) * 512)) ] || { echo "graficos no cabe"; exit 1; }
$AVB add_hashtree_footer --image $W/graficos.erofs --partition_name sdgraficos --partition_size $(((E5 - G5 + 1) * 512)) --hash_algorithm sha256 --do_not_generate_fec
dd if=$W/graficos.erofs of=$A bs=512 seek=$G5 conv=notrunc status=none
# vbmeta propia: descriptores de system (cadena con su clave del emulador), product y system_dlkm (sin cambios) + los nuevos de
# vendor, system_ext y sdgraficos (los del mismo nombre sustituyen a los viejos). init de primera etapa compara su resumen con el
# del bootconfig antes de montar; sin clave de hardware que lo ancle, el estado honesto es "yellow" (clave del usuario).
read S1 E1 <<<"$(sgdisk -i 1 $A | awk '/First sector/{f=$3} /Last sector/{l=$3} END{print f, l}')"
dd if=/dev/zero of=$A bs=512 seek=$S1 count=$((E1 - S1 + 1)) conv=notrunc status=none
if [ "$VERIFICADO" = 1 ]; then
  [ -f "$LLAVE" ] || { mkdir -p "$(dirname "$LLAVE")"; openssl genrsa -out "$LLAVE" 4096 2>/dev/null; }
  mkdir -p $W/avb; read Q0 Q1 <<<"$(sgdisk -i 1 "$IMG/system.img" | awk '/First sector/{f=$3} /Last sector/{l=$3} END{print f, l}')"
  dd if="$IMG/system.img" of=$W/avb/emulador.img bs=512 skip=$Q0 count=$((Q1 - Q0 + 1)) status=none
  # vbmeta encadenada de system (está al final de su partición): calculate_vbmeta_digest la busca como system.img en el mismo directorio.
  read SYO SYT <<<"$(python3 $F/lp_particiones.py $A $(( $(sgdisk -i 2 $A | awk '/First sector/{print $3}') * 512 )) | awk '$1=="system"{print $2, $3}')"
  read VOF VSZ <<<"$(dd if=$A bs=1 skip=$((SYO + SYT - 64)) count=64 status=none | python3 -c 'import sys,struct; d=sys.stdin.buffer.read(); assert d[:4]==b"AVBf"; print(*struct.unpack(">QQ", d[20:36]))')"
  dd if=$A of=$W/avb/system.img bs=1 iflag=skip_bytes,count_bytes skip=$((SYO + VOF)) count=$VSZ status=none
  $AVB make_vbmeta_image --output $W/avb/vbmeta.img --key "$LLAVE" --algorithm SHA256_RSA4096 --include_descriptors_from_image $W/avb/emulador.img \
    --include_descriptors_from_image $W/vendor_hv.erofs --include_descriptors_from_image $W/system_ext_hv.erofs --include_descriptors_from_image $W/graficos.erofs
  [ $(stat -c %s $W/avb/vbmeta.img) -le $(((E1 - S1 + 1) * 512)) ]
  dd if=$W/avb/vbmeta.img of=$A bs=512 seek=$S1 conv=notrunc status=none
  DG=$($AVB calculate_vbmeta_digest --image $W/avb/vbmeta.img --hash_algorithm sha256)
  sed -i '/androidboot.verifiedbootstate\|androidboot.veritymode\|androidboot.vbmeta/d' $W/bootconfig.txt
  printf 'androidboot.%s = "%s"\n' verifiedbootstate yellow veritymode enforcing vbmeta.device_state locked vbmeta.hash_alg sha256 \
    vbmeta.size $(( $(stat -c %s $W/avb/vbmeta.img) + VSZ )) vbmeta.digest $DG >> $W/bootconfig.txt
  cp $W/ramdisk.lz4 $W/ramdisk-bc.img; $K/tools/bootconfig/bootconfig -a $W/bootconfig.txt $W/ramdisk-bc.img
  mcopy -o -i $D/efi.img $W/ramdisk-bc.img ::/ramdisk.img; dd if=$D/efi.img of=$D/arranque.raw bs=512 seek=2048 conv=notrunc status=none
  qemu-img convert -f raw -O vhdx -o subformat=dynamic $D/arranque.raw "$F/arranque.vhdx"
else
  dd if="$IMG/system.img" of=$A bs=512 skip=$(sgdisk -i 1 "$IMG/system.img" | awk '/First sector/{print $3}') seek=$S1 count=$((E1 - S1 + 1)) conv=notrunc status=none
fi
sgdisk -p $A | tail -4
# Convertir aparte y sustituir al final: si falla (p. ej. sin espacio) el android.vhdx en uso queda intacto (revisión Gemini).
rm -f "$F/android.vhdx.tmp"; qemu-img convert -f raw -O vhdx -o subformat=dynamic $A "$F/android.vhdx.tmp"   # en línea propia: set -e corta si falla
[ ! -f "$F/android.vhdx" ] || mv -f "$F/android.vhdx" "$F/android.vhdx.anterior"   # el anterior, hasta ver que Android arranca (revisión Codex)
mv -f "$F/android.vhdx.tmp" "$F/android.vhdx"
ls -la "$F"/*.vhdx
