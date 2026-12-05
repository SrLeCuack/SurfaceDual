// Prueba en la VM (X1) del hijo real de sonda.cpp (clear por D3D12 + dibujo por Mesa), sin tocar propiedades, marcas ni caché.
// Imprime las etapas con su tiempo y el código de salida del hijo. Uso: prueba_vm [veces]. La compila simular.sh.
#include "../gralloc/comun.h"
#include <EGL/egl.h>
#include <GLES2/gl2.h>
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <sys/wait.h>
#include <time.h>
static int t_open(const char *p, int f, int m = 0) { if (!strncmp(p, "/data/vendor/sdgpu", 18)) { errno = ENOENT; return -1; } return open(p, f, m); }
static int t_set(const char *k, const char *v) { printf("  (no se pone %s=%s)\n", k, v); return 0; }
#define open t_open
#define __system_property_set t_set
#define main sonda_main
#ifdef SIN_DRAW
#define glDrawArrays(...) (void)0   // como en el X2: el draw se pierde y queda el clear (debe salir 21)
#endif
#include "sonda.cpp"
#undef main
#undef open
static double ms() { timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1e3 + t.tv_nsec / 1e6; }
int main(int argc, char **argv) {
    int veces = argc > 1 ? atoi(argv[1]) : 1, mal = 0;
    for (int i = 0; i < veces; i++) {
        int tubo[2]; if (pipe2(tubo, O_CLOEXEC | O_NONBLOCK)) return 2;
        double t0 = ms();
        pid_t h = fork();
        if (h < 0) return 2;
        if (h == 0) _exit(prueba(tubo[1]));
        close(tubo[1]);
        int est = 0; char e; double tc = 0, td = 0;
        for (;;) {
            pid_t r = waitpid(h, &est, WNOHANG);
            while (read(tubo[0], &e, 1) == 1) (e == 'c' ? tc : td) = ms() - t0;
            if (r == h) break;
            if (ms() - t0 > 20000) { kill(h, SIGKILL); printf("COLGADO\n"); est = SIGKILL; break; }   // cuenta como fallo
            usleep(1000);
        }
        close(tubo[0]);
        printf("vez %d: clear %.0f ms, draw enviado %.0f ms, fin %.0f ms, estado 0x%x (%s)\n", i, tc, td, ms() - t0, est,
               WIFEXITED(est) && !WEXITSTATUS(est) ? "BIEN" : "MAL");
        mal += !(WIFEXITED(est) && !WEXITSTATUS(est));
    }
    return mal != 0;
}
