#!/bin/bash
# Un controlador de GPU nuevo puede pedir funciones de glibc que el shim no tiene: dlopen falla y Android queda sin gráficos (issue #11).
# Uso: comprobar_simbolos.sh <carpeta con las libs ya adaptadas> <carpeta de Bionic>   (28/11)
# Cada símbolo indefinido no débil de las libs de la GPU debe definirlo alguna lib que se carga junto a ellas.
set -eo pipefail
command -v llvm-nm >/dev/null || { echo "ERROR: falta llvm-nm para comprobar el controlador de la GPU"; exit 1; }
G=$1; B=$2; V=$(cat "$G/version_umd.txt" 2>/dev/null || echo desconocido)
T=$(mktemp -d); trap 'rm -rf $T' EXIT
LIBS="libglibcshim.so libstdc++.so.6 libgcc_s.so.1 libdxcore.so libd3d12.so libd3d12core.so libqcdx12arm64wslum.so qcgpuarm64compilercore.so"
for n in $LIBS; do llvm-nm -D --undefined-only "$G/$n" | awk '$1=="U"{print $2}'; done | sed 's/@.*//' | sort -u > $T/pedidos
for f in "$G"/*.so* "$B"/libc.so "$B"/libm.so "$B"/libdl.so; do llvm-nm -D --defined-only "$f"; done | awk '{print $NF}' | sed 's/@.*//' | sort -u > $T/definidos
[ -s $T/pedidos ] || { echo "ERROR: no se pudieron leer los símbolos del controlador de la GPU ($V)"; exit 1; }
comm -23 $T/pedidos $T/definidos > $T/faltan
echo "símbolos revisados: $(wc -l < $T/pedidos), faltan: $(wc -l < $T/faltan)"
[ -s $T/faltan ] && { echo "ERROR: el controlador de la GPU ($V) pide funciones que faltan: $(tr '\n' ' ' < $T/faltan)"; exit 1; }
exit 0
