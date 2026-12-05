// Simulación de la lógica de decisión de sonda.cpp (issue #14) sin GPU: se incluye el fuente real y se sustituyen el hijo
// (fork), las propiedades y las rutas. Corre en WSL (glibc); la compila y la corre simular.sh. SIM = comportamiento del hijo;
// FUERZA = vendor.sd.gpu_force.
#include "../gralloc/comun.h"
#include <EGL/egl.h>
#include <GLES2/gl2.h>
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <sys/wait.h>
#include <time.h>
#include <string>
static std::string base;
static const char *R(const char *p) {
    static std::string s[8]; static int i;
    if (strncmp(p, "/data/vendor/sdgpu", 18) && strncmp(p, "/vendor/lib64/wsl/", 18)) return p;
    std::string &x = s[i++ % 8]; x = base + p; return x.c_str();
}
static int t_open(const char *p, int f, int m = 0) { return open(R(p), f, m); }
static FILE *t_fopen(const char *p, const char *m) { return fopen(R(p), m); }
static int t_access(const char *p, int m) { return access(R(p), m); }
static int t_rename(const char *a, const char *b) { return rename(R(a), R(b)); }
static int t_unlink(const char *p) { return unlink(R(p)); }
static int sim_tubo = -1;
static int t_pipe2(int fd[2], int fl) { int r = pipe2(fd, fl); sim_tubo = fd[1]; return r; }
static pid_t t_fork() {
    pid_t h = fork();
    if (h) return h;
    const char *s = getenv("SIM"); if (!s) s = "ok";
    auto etapa = [](const char *e) { if (write(sim_tubo, e, 1) != 1) _exit(99); usleep(50000); };
    if (!strcmp(s, "clearfalla")) _exit(15);
    if (!strcmp(s, "clearcuelga")) for (;;) pause();
    etapa("c");
    if (!strcmp(s, "eglfalla")) _exit(30);
    if (!strcmp(s, "eglcuelga")) for (;;) pause();
    if (!strcmp(s, "eglcae")) raise(SIGSEGV);
    etapa("d");
    if (!strcmp(s, "drawcuelga")) for (;;) pause();   // X2: la fence del draw no termina
    if (!strcmp(s, "drawmal")) _exit(21);              // X2: el draw se pierde, queda el clear
    if (!strcmp(s, "drawcae")) raise(SIGSEGV);
    _exit(0);
}
static int t_set(const char *k, const char *v) { printf("%s=%s ", k, v); return 0; }
static int t_get(const char *, char *v) { const char *f = getenv("FUERZA"); strcpy(v, f ? f : "auto"); return strlen(v); }
#define open t_open
#define fopen t_fopen
#define access t_access
#define rename t_rename
#define unlink t_unlink
#define pipe2 t_pipe2
#define fork t_fork
#define __system_property_set t_set
#define __system_property_get t_get
#define main sonda_main
#include "sonda.cpp"
#undef main
int main(int, char **argv) { base = argv[1]; int r = sonda_main(1, argv); printf("\n"); return r; }
