// sdcarpetas: carpetas de Windows dentro de Android (lado Windows: RutaA/fase4/host/HvCarpetas.cs).
// Escucha en vsock 5008. HvCarpetas.exe (Windows) abre dos conexiones y manda un byte: 'P' = 9P2000.L, que monta el
// kernel (trans=fd) en RAIZ y se enlaza en /data/media/0/<carpeta> (MediaStore, galerías y Files lo ven como propio);
// 'N' = avisos de carpetas cambiadas desde Windows, que se piden escanear a MediaStore.
// Reposo: bloqueado en poll() (0 % de CPU). Si el 9P se corta (ayudante reiniciado), desmonta y espera otra conexión.
// Arranca antes que MediaProvider y monta en cuanto /data/media/0 está descifrado: su escaneo al montar el volumen ya ve
// Windows. Si MediaProvider muere, vold quita con MNT_DETACH /mnt/pass_through (y por propagación nuestros enlaces) y lo
// rehace sin ellos: el cambio en /proc/self/mountinfo (POLLPRI, sin sondeo) los rehace al momento.
// Si Windows llega tarde, el escaneo no borra sus filas: el directorio de Android que queda debajo de cada enlace lleva un
// .nomedia "limpio" (ver ocultar()). Una carpeta que Android cree después se enlaza al momento (inotify sobre datos).
//   sdcarpetas [datos=/data/media/0]   (el argumento solo para probar fuera de Android)
#define _GNU_SOURCE   // POLLRDHUP, accept4
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/inotify.h>
#include <sys/mount.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/xattr.h>
#include <unistd.h>
#include <linux/vm_sockets.h>

#define PUERTO 5008
#define RAIZ "/mnt/vendor/windows"
#define PASO "/mnt/pass_through/0/emulated/0"   // lo que lee MediaProvider (bind de /data/media, peer de /data)
static const char *const carpetas[] = {"Movies", "Pictures", "Download", "Documents", "DCIM"};
static const char *datos = "/data/media/0";

static unsigned sin_escanear;   // carpetas con un aviso atendido sin escanear (aún sin enlace en PASO) o cuyo fork falló: se escanean enteras en cuanto se pueda (cada 30 s), también entre montajes
static unsigned sin_propagar;   // carpetas cuyo enlace no llegó a PASO: no se reintentan hasta otro montaje (9P o PASO)
static unsigned long long paso_id;   // id de montaje de PASO (0 = sin montar); vold puede rehacerlo entre dos despertares
static int sesion_previa;   // ya hubo una sesión 9P con este HvCarpetas: lo que cambió en la pausa llega por el canal de avisos
static int ce_cifrado;   // el último intento de montar dijo "CE aún cifrado": nada montado ni por montar
static int quieto;   // el host va a pausar la VM: enlaces y 9P ya soltados, no se vuelve a montar hasta otra conexión 'P' (el 9P viejo muere en la pausa)
static int paso_nuevo;   // PASO montado en este despertar: MediaProvider va a escanear el volumen entero (REASON_MOUNTED)

// Se mira en cada despertar, con o sin 9P: así una conexión tardía de Windows no se confunde con un volumen recién montado.
static void mirar_paso(void) {
#ifdef __ANDROID__
    struct statx x;
    paso_nuevo = 0;
    if (statx(AT_FDCWD, PASO, 0, STATX_MNT_ID, &x)) paso_id = 0, sin_propagar = 0;
    else if (x.stx_mnt_id != paso_id) paso_id = x.stx_mnt_id, sin_propagar = 0, paso_nuevo = 1;
#else
    paso_id = 1;
#endif
}

static void desmontar(void) {
    char d[256];
    sin_propagar = 0;
    for (unsigned i = 0; i < sizeof carpetas / sizeof *carpetas; i++) {
        snprintf(d, sizeof d, "%s/%s", datos, carpetas[i]);
        umount2(d, MNT_DETACH);   // solo quita el enlace: lo que Android guardó antes debajo sigue ahí
    }
    umount2(RAIZ, MNT_DETACH);
}

// Escanear en MediaStore una carpeta ("Movies/Series"), por la shell como "am broadcast" (dominio shell: cmd/binder).
// 0 = pedido (o prueba en el host); -1 = no se pudo lanzar (fork): no se confirma al host y se reenvía al reconectar.
static int escanear(const char *rel) {
    char uri[1400] = "file:///storage/emulated/0/", *o = uri + strlen(uri);
    for (const unsigned char *c = (const unsigned char *)rel; *c && o < uri + sizeof uri - 4; c++)
        if ((*c >= 'a' && *c <= 'z') || (*c >= 'A' && *c <= 'Z') || (*c >= '0' && *c <= '9') || strchr("/-._~", *c)) *o++ = *c;
        else o += sprintf(o, "%%%02X", *c);
    *o = 0;
#ifdef __ANDROID__
    pid_t hijo = fork();
    if (hijo < 0) return -1;
    if (hijo == 0) {
        int n = open("/dev/null", O_RDWR);
        dup2(n, 0); dup2(n, 1); dup2(n, 2);
        if (n > 2) close(n);
        // cmd pasa su stdio a system_server: que lo abra la shell (sus fd sí los puede usar; los nuestros no, medido 17/11).
        execl("/system/bin/sh", "sh", "-c", "exec cmd activity broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d \"$0\" -p \"$1\" </dev/null >/dev/null 2>&1",
              uri, "com.google.android.providers.media.module", (char *)0);
        _exit(127);
    }
#else
    printf("escanear %s\n", uri);
#endif
    return 0;
}

static int igual(const struct stat *a, const struct stat *b) { return a->st_dev == b->st_dev && a->st_ino == b->st_ino; }

// .nomedia en el directorio de Android de debajo (d, aún sin enlace) con su propia ruta dentro: MediaProvider lo da por
// "no sucio" (FileUtils.isDirectoryDirty), salta la carpeta y la deja fuera del borrado (ModernMediaScanner mExcludeDirs).
// Con el enlace puesto no se ve: la carpeta de Windows se escanea normal. w = la de Windows: nunca se escribe en ella.
static void ocultar(const char *d, const char *nombre, const struct stat *w) {
    char ruta[300], hay[300], ctx[256];
    struct stat s;
    int dir = open(d, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (dir < 0) return;
    int n = snprintf(ruta, sizeof ruta, "/storage/emulated/0/%s", nombre), fd;
    if (fstat(dir, &s) || s.st_dev == w->st_dev) { close(dir); return; }
    if ((fd = openat(dir, ".nomedia", O_RDONLY | O_NOFOLLOW | O_CLOEXEC)) >= 0) {
        ssize_t r = read(fd, hay, sizeof hay);
        close(fd);
        if (r == n && !memcmp(hay, ruta, n)) { close(dir); return; }   // ya está (lo normal): no se reescribe
    }
    // Se prepara completo aparte y se publica con rename: un escaneo nunca ve un .nomedia a medias ("sucio").
    unlinkat(dir, ".nomedia.sd", 0);
    if ((fd = openat(dir, ".nomedia.sd", O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0660)) < 0) { perror(d); close(dir); return; }
    int bien = write(fd, ruta, n) == n;
    ssize_t c = fgetxattr(dir, "security.selinux", ctx, sizeof ctx);   // la etiqueta (y nivel MLS) del directorio
    if (c > 0 && fsetxattr(fd, "security.selinux", ctx, c, 0)) perror(d);   // antes que el dueño: aún es nuestro
    if (fchown(fd, s.st_uid, s.st_gid)) perror(d);
    close(fd);
    if (!bien || renameat(dir, ".nomedia.sd", dir, ".nomedia")) { perror(d); unlinkat(dir, ".nomedia.sd", 0); }
    close(dir);
}

// ¿La carpeta de primer nivel de rel ("Movies/Series") es la de Windows vista desde PASO? Si no, escanearla vería la de debajo.
static int llega(const char *rel) {
    char o[300], p[300];
    struct stat a, b;
    int n = strcspn(rel, "/");
    snprintf(o, sizeof o, RAIZ "/%.*s", n, rel);
    snprintf(p, sizeof p, PASO "/%.*s", n, rel);
    return !stat(o, &a) && !stat(p, &b) && igual(&a, &b);
}

// Anota la carpeta de primer nivel de rel ("Movies/Series") para escanearla entera cuando llegue a PASO.
static void anotar(const char *rel) {
    unsigned n = strcspn(rel, "/");
    for (unsigned i = 0; i < sizeof carpetas / sizeof *carpetas; i++)
        if (strlen(carpetas[i]) == n && !strncmp(carpetas[i], rel, n)) sin_escanear |= 1u << i;
}

// Enlaza en /data/media/0 cada carpeta de Windows que falte ahí o en PASO (vold lo rehace sin ella). Idempotente: lo que ya
// está bien no se toca, y un enlace que falla no cambia mountinfo, así que no se reintenta en bucle.
// escanea: tras montar por primera vez (o HvCarpetas nuevo) se escanean las 5; tras una pausa, solo lo que avise Windows.
static void enlazar(int escanea) {
    struct stat w, s;
    char o[256], d[256], p[256];
    if (!paso_id) return;   // vold aún no lo montó (o lo rehace, no recursivo): esperar a su evento
    for (unsigned i = 0; i < sizeof carpetas / sizeof *carpetas; i++) {
        snprintf(o, sizeof o, RAIZ "/%s", carpetas[i]);
        snprintf(d, sizeof d, "%s/%s", datos, carpetas[i]);
        snprintf(p, sizeof p, PASO "/%s", carpetas[i]);
        if ((sin_propagar >> i & 1) || stat(o, &w) || stat(d, &s)) continue;   // Windows o Android no tienen esa carpeta
        if (igual(&s, &w) && (stat(p, &s) || igual(&s, &w))) continue;   // ya enlazada (PASO ausente: vold lo está rehaciendo)
        umount2(d, MNT_DETACH);   // el enlace que ya no llega a PASO: el nuevo sí se propaga
        ocultar(d, carpetas[i], &w);
        if (mount(o, d, NULL, MS_BIND, NULL)) fprintf(stderr, "bind %s: %s\n", d, strerror(errno));
        else {
            fprintf(stderr, "sdcarpetas: %s enlazada\n", carpetas[i]);
            if (stat(p, &s)) {}   // PASO se fue a mitad: el próximo evento lo rehace
            else if (!igual(&s, &w)) { sin_propagar |= 1u << i; fprintf(stderr, "sdcarpetas: %s no llega a " PASO "\n", carpetas[i]); }
            // Con el volumen recién montado no: su escaneo completo ya la ve, y uno dirigido que MediaProvider corra mientras
            // prepara su vista vio la carpeta de debajo (medido 30/11: 1537 filas de Download borradas y reinsertadas).
            else if (!paso_nuevo && escanea) { if (escanear(carpetas[i]) < 0) sin_escanear |= 1u << i; else sin_escanear &= ~(1u << i); }   // el escaneo entero cubre lo anotado
        }
    }
}

// "!pausa" del host (justo antes de Suspend-VM): una pausa con el 9P en uso hace que un escaneo de MediaProvider vea E/S errónea en lo que ya recorrió y borre sus filas
// (medido 1/12: 4 758 filas). Sin umount a la fuerza (sin MNT_DETACH): EBUSY = alguien las tiene abiertas (un escaneo) y se contesta "!ocupado" (el host reintenta).
// Soltadas, MediaProvider solo ve la barrera .nomedia de debajo (ver ocultar()) hasta que se reanude y se vuelvan a enlazar.
static int quietar(void) {
    char d[256];
    int ocupado = 0;
    for (unsigned i = 0; i < sizeof carpetas / sizeof *carpetas; i++) {
        snprintf(d, sizeof d, "%s/%s", datos, carpetas[i]);
        if (umount2(d, 0) && errno == EBUSY) ocupado = 1;   // EINVAL: no estaba enlazada
    }
    if (!ocupado && umount2(RAIZ, 0) && errno != EINVAL) ocupado = 1;
    if (ocupado) { enlazar(0); return 0; }   // las que se soltaron vuelven (barrera: nada se borra mientras tanto)
    sin_propagar = 0;
    return 1;
}

static int montar(int fd) {
    struct stat st;
    char op[512], d[256], ctx[160] = "";
    unsigned i = 0;
    do snprintf(d, sizeof d, "%s/%s", datos, carpetas[i]);   // CE cifrado: sin nombres legibles, se espera al siguiente evento
    while (stat(d, &st) && ++i < sizeof carpetas / sizeof *carpetas);
    if (i == sizeof carpetas / sizeof *carpetas) return 1;
    unsigned uid = st.st_uid;   // dueño de las carpetas de /data/media/0: MediaProvider (u0_a208)
#ifdef __ANDROID__
    // 9p no guarda etiquetas: superbloque labeledfs (statfs de MediaProvider) y archivos media_rw_data_file con el nivel
    // MLS de MediaProvider (levelFrom=all de su uid); con s0 a secas SELinux le niega crear (medido 17/11).
    unsigned app = uid % 100000 - 10000, u = uid / 100000;
    if (uid % 100000 >= 10000)
        snprintf(ctx, sizeof ctx, ",fscontext=u:object_r:labeledfs:s0,context=\"u:object_r:media_rw_data_file:s0:c%u,c%u,c%u,c%u\"",
                 app & 0xff, 256 + (app >> 8 & 0xff), 512 + (u & 0xff), 768 + (u >> 8 & 0xff));
    else snprintf(ctx, sizeof ctx, ",context=u:object_r:media_rw_data_file:s0");
#endif
    // aname = ese dueño; cache=mmap: lectura anticipada (vídeo) y mmap, pero metadatos siempre al día (lo que cambie
    // Windows se ve al momento).
    snprintf(op, sizeof op, "trans=fd,rfdno=%d,wfdno=%d,version=9p2000.L,msize=1048576,cache=mmap,access=client,aname=%u%s",
             fd, fd, uid, ctx);
    mkdir(RAIZ, 0700);
    if (mount("windows", RAIZ, "9p", MS_NOSUID | MS_NODEV | MS_NOEXEC, op)) { perror("mount 9p"); return -1; }
    int primera = !sesion_previa;
    sesion_previa = 1;
    enlazar(primera);
    return 0;
}

int main(int argc, char **argv) {
    if (argc > 1) datos = argv[1];
    signal(SIGCHLD, SIG_IGN);   // los "sh" de escanear() no quedan zombis
    signal(SIGPIPE, SIG_IGN);
    int l = socket(AF_VSOCK, SOCK_STREAM | SOCK_CLOEXEC, 0);
    struct sockaddr_vm a = {.svm_family = AF_VSOCK, .svm_port = PUERTO, .svm_cid = VMADDR_CID_ANY};
    if (l < 0 || bind(l, (struct sockaddr *)&a, sizeof a) || listen(l, 4)) { perror("vsock"); return 1; }
    int p9 = -1, av = -1, montado = 0, mi = open("/proc/self/mountinfo", O_RDONLY | O_CLOEXEC);
    if (mi < 0) perror("mountinfo");   // sin él no se rehacen los enlaces si vold los quita
    int in = inotify_init1(IN_NONBLOCK | IN_CLOEXEC), vigila = -1;   // carpetas nuevas en datos
    char padre[256];   // y en su padre, por si datos aún no existe (vold lo crea al preparar el usuario): su creación despierta
    snprintf(padre, sizeof padre, "%s", datos);
    if (strrchr(padre, '/')) *strrchr(padre, '/') = 0;
    if (in >= 0 && inotify_add_watch(in, *padre ? padre : "/", IN_CREATE | IN_MOVED_TO | IN_ONLYDIR) < 0) perror(padre);
    if (in < 0) perror("inotify");
    char lin[2048];
    size_t n = 0;
    mirar_paso();   // estado inicial: un PASO que ya estaba (sdcarpetas reiniciado) no cuenta como recién montado
    paso_nuevo = 0;
    for (;;) {
        // Del 9P solo interesa el cierre (el kernel lee sus datos): POLLRDHUP sin POLLIN.
        struct pollfd pf[5] = {{l, POLLIN, 0}, {p9, POLLRDHUP, 0}, {av, POLLIN, 0}, {mi, POLLPRI, 0}, {in, POLLIN, 0}};
        if (poll(pf, 5, sin_escanear ? 30000 : -1) < 0) { if (errno == EINTR) continue; perror("poll"); return 1; }
        mirar_paso();
        if (pf[4].revents) {   // basta con despertar (abajo se reconcilia); se vacía hasta EAGAIN
            char ev[4096];
            for (ssize_t r; (r = read(in, ev, sizeof ev)) > 0;)
                for (char *e = ev; e < ev + r; e += sizeof(struct inotify_event) + ((struct inotify_event *)e)->len)
                    if (((struct inotify_event *)e)->mask & IN_IGNORED) vigila = -1;   // datos borrado o desmontado: rearmar
        }
        if (pf[1].revents) {
            fprintf(stderr, "sdcarpetas: 9P cerrado, desmonto\n");
            if (montado) desmontar();
            close(p9); p9 = -1; montado = 0; quieto = 0;
        }
        if (pf[2].revents) {   // solo se lee aquí; las líneas se atienden al final de la vuelta, con el 9P ya aceptado y montado si tocaba
            ssize_t r = read(av, lin + n, sizeof lin - 1 - n);
            if (r <= 0) { close(av); av = -1; n = 0; }
            else { n += r; lin[n] = 0; }
        }
        if (pf[0].revents & POLLIN) {
            struct sockaddr_vm p;
            socklen_t pl = sizeof p;
            int c = accept4(l, (struct sockaddr *)&p, &pl, SOCK_CLOEXEC);
            struct timeval t = {5, 0};
            char tipo = 0;   // sin continue: la reconciliación de abajo no se salta (el evento de mountinfo ya se consumió)
            if (c < 0) {}
            else if (setsockopt(c, SOL_SOCKET, SO_RCVTIMEO, &t, sizeof t), p.svm_cid != VMADDR_CID_HOST || read(c, &tipo, 1) != 1) close(c);   // solo Windows
            else if (tipo == 'P') {
                if (p9 >= 0) { if (montado) desmontar(); close(p9); }
                struct timeval sin = {0, 0};
                setsockopt(c, SOL_SOCKET, SO_RCVTIMEO, &sin, sizeof sin);   // el kernel lee sin plazo
                p9 = c; montado = 0; quieto = 0; ce_cifrado = 0;   // se monta abajo, en cuanto /data/media/0 esté descifrado
            } else if (tipo == 'N' || tipo == 'n') {
                if (tipo == 'N') sesion_previa = 0;   // HvCarpetas nuevo: pudo perderse algo mientras no estuvo
                if (av >= 0) close(av);
                av = c; n = 0;
            } else close(c);
        }
        // datos puede no existir aún en zygote-start (vold lo crea al preparar el usuario): se reintenta en cada despertar,
        // antes de reconciliar, para que una carpeta creada después de este punto dé evento.
        if (in >= 0 && vigila < 0) vigila = inotify_add_watch(in, datos, IN_CREATE | IN_MOVED_TO | IN_ONLYDIR);
        if (p9 >= 0 && !montado && !quieto) {
            int r = montar(p9);   // 1 = CE aún cifrado
            ce_cifrado = r == 1;
            if (r < 0) { close(p9); p9 = -1; } else montado = !r;
        } else if (montado) enlazar(1);
        for (unsigned i = 0; montado && !paso_nuevo && sin_escanear && i < sizeof carpetas / sizeof *carpetas; i++)
            if ((sin_escanear >> i & 1) && llega(carpetas[i]) && escanear(carpetas[i]) == 0) sin_escanear &= ~(1u << i);
        if (av >= 0 && n > 0) {   // atender los avisos del host (al final: la conexión P pendiente ya se aceptó y se montó)
            char resto[sizeof lin], *ini = lin, *fin;
            size_t m = 0;
            while ((fin = strchr(ini, '\n'))) {
                *fin = 0;
                // Del host (más fiable), pero se valida igual: relativa, sin "..", a una de las carpetas.
                // El host reenvía lo que no confirmo (la sesion se cae en una pausa antes de leerlo): se devuelve la linea tal cual cuando
                // ya se atendió. Sin confirmar si el 9P se cerro en este mismo despertar. La linea vacia es relleno del host.
                if (!strcmp(ini, "!pausa")) {
                    // Siempre se contesta (el host no da por soltado a un invitado que calla). Con un 9P por montar (o una conexión P sin aceptar): "!ocupado", se reintenta.
                    struct pollfd pend = {l, POLLIN, 0};
                    int por_montar = !montado && (poll(&pend, 1, 0) > 0 || (p9 >= 0 && !quieto && !ce_cifrado));
                    if (!por_montar && (!montado || quietar())) { quieto = 1; montado = 0; if (dprintf(av, "!ok\n") < 0) {} }
                    else if (dprintf(av, "!ocupado\n") < 0) {}
                } else if (!(montado && paso_id)) {
                    size_t k = strlen(ini);   // sin 9P o sin PASO aún: se guarda tal cual para cuando haya (como antes, que no se leía hasta entonces)
                    if (k) { memcpy(resto + m, ini, k); resto[m + k] = '\n'; m += k + 1; }
                } else if (*ini) {
                    // paso_nuevo: lo cubre el escaneo del volumen. Sin enlace en PASO (llega()=0) no hay nada que escanear aún: se anota y se escanea entera al enlazarse.
                    int valida = !strstr(ini, "..") && ini[0] != '/', hecho = 1;
                    if (valida && !paso_nuevo) { if (llega(ini)) hecho = escanear(ini) == 0; else anotar(ini); }
                    if (hecho && dprintf(av, "%s\n", ini) < 0) {}
                }
                ini = fin + 1;
            }
            size_t t = strlen(ini);
            if (m + t < sizeof lin - 1) { memcpy(lin, resto, m); memmove(lin + m, ini, t + 1); n = m + t; }
            else n = 0;   // línea absurda o demasiado acumulado: se descarta
        }
    }
}
