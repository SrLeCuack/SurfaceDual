# Corre un paso largo (un script de compilación) con toda su salida en un registro, con traza (bash -x). Si falla, enseña las
# últimas líneas y dónde está el registro completo: antes iba a /dev/null y el instalador decía "el motivo está arriba" sin motivo (issue #12).
# Uso: . paso.sh; sd_paso <nombre> <script> [args]     Registros en $SD_LOGS (por omisión /opt/fase4/registros).
sd_paso() {
  local n=$1 l=${SD_LOGS:-/opt/fase4/registros} rc=0; shift; mkdir -p "$l"
  bash -x "$@" >"$l/$n.log" 2>&1 || rc=$?
  [ $rc = 0 ] && return 0
  echo "ERROR: el paso «$n» falló (código $rc). Últimas líneas de su registro ($l/$n.log):" >&2; tail -n 40 "$l/$n.log" >&2; exit $rc
}

# curl con reintentos: android.googlesource.com devuelve 503 sueltos (reproducido en issue #12) y un solo fallo cortaba el armado.
SD_CURL="curl -fsSL --retry 6 --retry-all-errors --retry-delay 5"
# Baja un .tar.gz/.xz y lo extrae en <destino> (opciones de tar detrás). Si falla borra el destino: así el "ya está hecho" ([ -d destino ]) no da por buena una carpeta a medias.
sd_bajar() {
  local u=$1 d=$2 t nuevo=1; shift 2; t=$(mktemp); sd_hay "$d" && nuevo=0   # solo se borra lo creado aquí (una carpeta vacía previa cuenta como creada aquí)
  $SD_CURL -o "$t" "$u" && mkdir -p "$d" && tar -x -f "$t" -C "$d" --warning=no-timestamp "$@" && { rm -f "$t"; return 0; }
  rm -rf "$t"; [ $nuevo = 1 ] && rm -rf "$d"; echo "ERROR: no se pudo bajar o extraer $u" >&2; return 1
}
# Archivo de gitiles (?format=TEXT = base64): primero a un archivo y luego se decodifica; un reintento a medias no puede mezclar bytes en el destino.
sd_texto() { local t; t=$(mktemp); $SD_CURL -o "$t" "$1" && base64 -d "$t" > "$2"; local rc=$?; rm -f "$t"; return $rc; }
# "Ya está": la carpeta existe y NO está vacía (un intento cortado de una versión anterior dejaba la carpeta vacía y se daba por descargada).
sd_hay() { [ -n "$(ls -A "$1" 2>/dev/null)" ]; }
