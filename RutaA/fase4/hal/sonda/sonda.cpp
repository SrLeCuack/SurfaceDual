// Sonda de GPU (28/11): decide vendor.sd.gpu_cpu antes de que arranquen surfaceflinger y los HAL gráficos (vendor.sdgpu.rc,
// exec_start en post-fs-data). Snapdragon X2: el UMD de Qualcomm crea el dispositivo D3D12 pero el trabajo nunca termina
// (microsoft/WSL#42101); un cuelgue ahí dejaba Android sin pantalla. La prueba corre en un hijo con tiempo límite: dibuja un
// clear en una textura 64x64, la copia a un READBACK y espera la fence; después dibuja un triángulo por Mesa (dibujo(), issue #14).
// OK -> gpu_cpu=0; fallo, cuelgue o caída -> gpu_cpu=1 (Android dibuja con llvmpipe y el composer manda los cuadros por CPU).
// Uso: sdsonda [cpu|gpu|probar]; sin argumento lee vendor.sd.gpu_force (el .rc lo copia de androidboot.sd_gpu del bootconfig).
// cpu y gpu fuerzan el modo y no prueban (así se prueba el compatible en un X1); probar = no vetar el Snapdragon X2: decide la
// prueba (en un X2, gpu vale como probar: nunca GPU sin prueba). Sin argumentos en la línea del servicio: init abortaba al expandir ${..:-}.
#include "../gralloc/comun.h"
#include <EGL/egl.h>
#include <GLES2/gl2.h>
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <sys/wait.h>
#include <time.h>

#define SLOG(p, ...) __android_log_print(p, "SurfaceDual", __VA_ARGS__)
constexpr char DIR[] = "/data/vendor/sdgpu", PENDIENTE[] = "/data/vendor/sdgpu/pendiente", CUELGUE[] = "/data/vendor/sdgpu/cuelgue";
constexpr char CACHE[] = "/data/vendor/sdgpu/cache", CACHE_TMP[] = "/data/vendor/sdgpu/cache.tmp";
constexpr int LIMITE_MS = 3000;   // por etapa: el clear, preparar EGL y el dibujo (3 etapas + 1 s de recogida; init da 12 s: vendor.sdgpu.rc)

// Caché de la prueba (G4, 30/11): la prueba carga el UMD y bloquea init ~205 ms en cada arranque. Clave = UMD de la imagen +
// versión del driver de Windows y GPU (DXCore, sin cargar el UMD); "sdsonda ok" la graba solo tras un arranque completo con GPU
// (vendor.sdgpu.rc) y el arranque que la usa la borra: si ese arranque falla, el siguiente vuelve a probar.
static bool leerUmd(char *umd, size_t n) {
    FILE *v = fopen("/vendor/lib64/wsl/version_umd.txt", "re");
    bool ok = v && fgets(umd, n, v);
    if (v) fclose(v);
    umd[strcspn(umd, "\n")] = 0;
    return ok;
}
// Snapdragon X2 (paquete qcdx8480: X2-45 en el issue #11, X2-90 en el #14; el X1 es qcdx8380): por GPU-PV los clear y las copias
// terminan, pero ningún draw (microsoft/WSL#42101: reproducido sin Mesa por un usuario; Microsoft reprodujo un cuelgue relacionado, drivers 32.0.149 a 32.0.181); el draw
// colgado deja el proceso en estado D y puede tumbar Windows. Por eso el X2 no prueba solo: CPU sin cargar el UMD, salvo "probar".
// shortcut: veto por nombre de paquete; cuando un driver X2 pase "probar" en un equipo real, acotar el veto a las versiones rotas.
static bool esX2(const char *umd) { return !strncmp(umd, "qcdx8480.", 9); }
// La marca de cuelgue lleva el paquete del driver: con otro driver (imagen regenerada) se vuelve a probar.
// 1: la marca es de este paquete; 0: no hay marca o es de otro; -1: no se pudo leer (se trata como cuelgue: no se borra a ciegas);
// 2: marca vacía de la sonda de la 1.1.1 o anterior (sin paquete): se trata como de este driver, salvo con "probar" o "gpu" (como en la
// 1.1.1, no caduca al cambiar de driver: la salida es SD_GPU=probar).
static int mismoTexto(const char *ruta, const char *t) {
    char c[256] = {};
    int fd = open(ruta, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return errno == ENOENT ? 0 : -1;
    ssize_t r = read(fd, c, sizeof c - 1);
    close(fd);
    return r < 0 ? -1 : r == 0 ? 2 : !strcmp(c, t);
}
static bool clave(char *k, size_t n) {
    char umd[256] = {};
    bool ok = leerUmd(umd, sizeof umd);
    void *dx = ok ? dlopen("libdxcore.so", RTLD_NOW) : nullptr;
    auto fabricaFn = dx ? (HRESULT (*)(REFIID, void **))dlsym(dx, "DXCoreCreateAdapterFactory") : nullptr;
    IDXCoreAdapterFactory *f = nullptr; IDXCoreAdapterList *l = nullptr; IDXCoreAdapter *a = nullptr;
    uint64_t drv = 0; DXCoreHardwareID hw = {};
    ok = fabricaFn && SUCCEEDED(fabricaFn(IID_PPV_ARGS(&f))) &&
         SUCCEEDED(f->CreateAdapterList(1, &DXCORE_ADAPTER_ATTRIBUTE_D3D12_GRAPHICS, IID_PPV_ARGS(&l))) && l->GetAdapterCount() &&
         SUCCEEDED(l->GetAdapter(0, IID_PPV_ARGS(&a))) && SUCCEEDED(a->GetProperty(DXCoreAdapterProperty::DriverVersion, &drv)) &&
         SUCCEEDED(a->GetProperty(DXCoreAdapterProperty::HardwareID, &hw));
    if (a) a->Release();
    if (l) l->Release();
    if (f) f->Release();
    return ok && snprintf(k, n, "s2 %s %llx %x:%x:%x:%x\n", umd,   // s2: sonda con dibujo; las aprobaciones de la sonda solo-clear no valen
         (unsigned long long)drv, hw.vendorID, hw.deviceID, hw.subSysID, hw.revision) < (int)n;
}
static bool aDisco() {   // el cambio de nombre o el borrado en DIR, a disco
    int d = open(DIR, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    bool ok = d >= 0 && fsync(d) == 0;
    if (d >= 0) close(d);
    return ok;
}
static bool cacheValida(const char *k) {
    char c[512] = {};
    int fd = open(CACHE, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    ssize_t r = read(fd, c, sizeof c - 1);
    close(fd);
    return r > 0 && !strcmp(c, k);
}

// El clear de la prueba es (255,0,255,255): la primera y la última esquina deben traerlo.
static bool pixelesOk(const uint8_t *fila0, const uint8_t *fila63) {
    static const uint8_t ok[4] = {255, 0, 255, 255};
    return !memcmp(fila0, ok, 4) && !memcmp(fila63 + 63 * 4, ok, 4);
}
static bool saleBien(int estado) { return WIFEXITED(estado) && WEXITSTATUS(estado) == 0; }

static bool verde(const uint8_t *p) { return p[0] < 8 && p[1] > 247 && p[2] < 8; }
// Dibujo real por el mismo camino que las apps (EGL del sistema -> Mesa d3d12 -> compilador de shaders y UMD): triángulo verde
// sobre un clear azul en un FBO 64x64 y lectura del centro. Avisa por el tubo antes del draw: lo anterior es preparación (si
// falla, la prueba no dice nada); desde el aviso, un cuelgue o un píxel que no es verde es la GPU. 0 = bien.
static int dibujo(int tubo) {
    EGLDisplay d = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    const EGLint ca[] = {EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT, EGL_NONE}, xa[] = {EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE};
    EGLConfig c; EGLint n = 0;
    if (d == EGL_NO_DISPLAY || !eglInitialize(d, nullptr, nullptr) || !eglChooseConfig(d, ca, &c, 1, &n) || n < 1) return 30;
    EGLContext x = eglCreateContext(d, c, EGL_NO_CONTEXT, xa);
    if (x == EGL_NO_CONTEXT || !eglMakeCurrent(d, EGL_NO_SURFACE, EGL_NO_SURFACE, x)) return 31;
    const char *r = (const char *)glGetString(GL_RENDERER);
    if (!r || !strstr(r, "D3D12")) return 32;   // no dibuja la GPU: este dibujo no la probaría
    GLuint t, f;
    glGenTextures(1, &t); glBindTexture(GL_TEXTURE_2D, t);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, 64, 64, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
    glGenFramebuffers(1, &f); glBindFramebuffer(GL_FRAMEBUFFER, f);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, t, 0);
    if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) return 33;
    const char *vs = "attribute vec2 p; void main() { gl_Position = vec4(p, 0.0, 1.0); }";
    const char *fs = "void main() { gl_FragColor = vec4(0.0, 1.0, 0.0, 1.0); }";
    GLuint v = glCreateShader(GL_VERTEX_SHADER), g = glCreateShader(GL_FRAGMENT_SHADER), p = glCreateProgram();
    glShaderSource(v, 1, &vs, nullptr); glCompileShader(v); glShaderSource(g, 1, &fs, nullptr); glCompileShader(g);
    glAttachShader(p, v); glAttachShader(p, g); glBindAttribLocation(p, 0, "p"); glLinkProgram(p);
    GLint ok = 0; glGetProgramiv(p, GL_LINK_STATUS, &ok);
    if (!ok) return 34;
    static const float tri[] = {-1, -1, 3, -1, -1, 3};
    glViewport(0, 0, 64, 64); glUseProgram(p);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, tri); glEnableVertexAttribArray(0);
    glClearColor(0, 0, 1, 1); glClear(GL_COLOR_BUFFER_BIT);
    if (write(tubo, "d", 1) != 1) return 35;
    glDrawArrays(GL_TRIANGLES, 0, 3);
    uint8_t px[4] = {};
    glReadPixels(32, 32, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, px);
    return verde(px) ? 0 : 21;
}

// Corre en el hijo (carga el UMD y toca /dev/dxg). Devuelve 0 si la GPU terminó el trabajo y el píxel es el esperado.
static int prueba(int tubo) {
    alarm(3 * LIMITE_MS / 1000 + 1);   // por si el padre muriera antes: SIGALRM mata al hijo (3 etapas)
    char k[512] = {};   // en el hijo: si DXCore se cuelga, lo cubre el mismo tiempo límite que la prueba
    // Caché de un solo uso: si no se pudo borrar (o el borrado no llega al disco), un cuelgue posterior la reutilizaría.
    if (clave(k, sizeof k) && cacheValida(k) && unlink(CACHE) == 0) {
        if (aDisco()) { SLOG(ANDROID_LOG_INFO, "prueba de GPU desde la caché: %s", k); return 0; }
    }
    ID3D12Device *d = sdg::dispositivo();
    if (!d) return 10;
    D3D12_COMMAND_QUEUE_DESC qd = {D3D12_COMMAND_LIST_TYPE_DIRECT};
    ID3D12CommandQueue *q = nullptr; ID3D12CommandAllocator *al = nullptr; ID3D12GraphicsCommandList *cl = nullptr; ID3D12Fence *f = nullptr;
    ID3D12DescriptorHeap *rtv = nullptr; ID3D12Resource *tex = nullptr, *rb = nullptr;
    D3D12_HEAP_PROPERTIES hd = {D3D12_HEAP_TYPE_DEFAULT}, hr = {D3D12_HEAP_TYPE_READBACK};
    D3D12_RESOURCE_DESC td = {};
    td.Dimension = D3D12_RESOURCE_DIMENSION_TEXTURE2D; td.Width = 64; td.Height = 64; td.DepthOrArraySize = 1; td.MipLevels = 1;
    td.Format = DXGI_FORMAT_R8G8B8A8_UNORM; td.SampleDesc.Count = 1; td.Flags = D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET;
    D3D12_RESOURCE_DESC bd = {};
    bd.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER; bd.Width = 256 * 64; bd.Height = 1; bd.DepthOrArraySize = 1; bd.MipLevels = 1;
    bd.SampleDesc.Count = 1; bd.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
    D3D12_DESCRIPTOR_HEAP_DESC dh = {D3D12_DESCRIPTOR_HEAP_TYPE_RTV, 1};
    if (FAILED(d->CreateCommandQueue(&qd, IID_PPV_ARGS(&q))) || FAILED(d->CreateCommandAllocator(qd.Type, IID_PPV_ARGS(&al))) ||
        FAILED(d->CreateCommandList(0, qd.Type, al, nullptr, IID_PPV_ARGS(&cl))) || FAILED(d->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&f))) ||
        FAILED(d->CreateDescriptorHeap(&dh, IID_PPV_ARGS(&rtv))) ||
        FAILED(d->CreateCommittedResource(&hd, D3D12_HEAP_FLAG_NONE, &td, D3D12_RESOURCE_STATE_RENDER_TARGET, nullptr, IID_PPV_ARGS(&tex))) ||
        FAILED(d->CreateCommittedResource(&hr, D3D12_HEAP_FLAG_NONE, &bd, D3D12_RESOURCE_STATE_COPY_DEST, nullptr, IID_PPV_ARGS(&rb)))) return 11;
    D3D12_CPU_DESCRIPTOR_HANDLE h = rtv->GetCPUDescriptorHandleForHeapStart();
    d->CreateRenderTargetView(tex, nullptr, h);
    const float rosa[4] = {1, 0, 1, 1};
    cl->ClearRenderTargetView(h, rosa, 0, nullptr);
    D3D12_RESOURCE_BARRIER b = {};
    b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    b.Transition = {tex, D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES, D3D12_RESOURCE_STATE_RENDER_TARGET, D3D12_RESOURCE_STATE_COPY_SOURCE};
    cl->ResourceBarrier(1, &b);
    D3D12_TEXTURE_COPY_LOCATION src = {tex, D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX}, dst = {rb, D3D12_TEXTURE_COPY_TYPE_PLACED_FOOTPRINT};
    dst.PlacedFootprint.Footprint = {td.Format, 64, 64, 1, 256};
    cl->CopyTextureRegion(&dst, 0, 0, 0, &src, nullptr);
    if (FAILED(cl->Close())) return 12;
    ID3D12CommandList *ls[] = {cl};
    q->ExecuteCommandLists(1, ls);
    // Evento nulo: SetEventOnCompletion bloquea hasta el valor (como en composer.cpp); si la GPU no termina, el padre mata al hijo.
    if (FAILED(q->Signal(f, 1)) || FAILED(f->SetEventOnCompletion(1, nullptr)) || f->GetCompletedValue() != 1) return 13;
    uint8_t *m = nullptr; D3D12_RANGE rango = {0, 256 * 64};
    if (FAILED(rb->Map(0, &rango, (void **)&m))) return 14;
    if (!pixelesOk(m, m + 63 * 256)) return 15;
    if (write(tubo, "c", 1) != 1) return 16;
    return dibujo(tubo);
}

static void poner(bool cpu, const char *motivo) {
    __system_property_set("vendor.sd.gpu_cpu", cpu ? "1" : "0");
    __system_property_set("vendor.sd.vk", cpu ? "0" : "surfacedual");   // el .rc lo pasa a ro.hardware.vulkan (ICD fijo en graficos.sh, solo con VULKAN=1)
    __system_property_set("vendor.mesa.gallium.driver", cpu ? "llvmpipe" : "d3d12");   // con la variable puesta Mesa no cae al otro driver: si d3d12 falla se nota   // Mesa lo lee como GALLIUM_DRIVER (os_get_android_option)
    SLOG(cpu ? ANDROID_LOG_WARN : ANDROID_LOG_INFO, "gpu_cpu=%d (%s)", cpu, motivo);
}

int main(int argc, char **argv) {
    {   uint8_t a[256 * 64] = {}, ok[4] = {255, 0, 255, 255};   // autocomprobación de la comparación y del estado del hijo
        assert(!pixelesOk(a, a + 63 * 256));
        memcpy(a, ok, 4); memcpy(a + 63 * 256 + 63 * 4, ok, 4);
        assert(pixelesOk(a, a + 63 * 256) && saleBien(0) && !saleBien(SIGKILL) && !saleBien(1 << 8));
        assert(esX2("qcdx8480.inf_arm64_41f82576e8525bff") && !esX2("qcdx8380.inf_arm64_8053adc44985505a") && !esX2(""));
        const uint8_t v[4] = {0, 255, 0, 255}, azul[4] = {0, 0, 255, 255};   // en el X2 el draw se pierde: queda el clear (o ceros)
        assert(verde(v) && !verde(azul) && !verde(a + 8) && mismoTexto("/proc/self/no_existe", "") == 0); }
    if (argc > 1 && !strcmp(argv[1], "ok")) {   // vendor.sdgpu_ok: arranque completo con GPU; temporal + rename: un corte no deja media clave
        char k[512] = {};
        if (!clave(k, sizeof k)) return 0;
        int fd = open(CACHE_TMP, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
        bool ok = fd >= 0 && write(fd, k, strlen(k)) == (ssize_t)strlen(k) && fsync(fd) == 0;
        if (fd >= 0) close(fd);
        if (!ok || rename(CACHE_TMP, CACHE)) unlink(CACHE_TMP);
        return 0;
    }
    char prop[PROP_VALUE_MAX] = {};
    if (argc <= 1) __system_property_get("vendor.sd.gpu_force", prop);
    const char *fuerza = argc > 1 ? argv[1] : prop;
    if (!strcmp(fuerza, "cpu")) { poner(true, "forzado por androidboot.sd_gpu=cpu"); return 0; }
    char umd[256] = {};
    // Sin el paquete del driver no se sabe si es un X2: no se toca la GPU (graficos.sh lo escribe siempre, junto a esta sonda).
    if (!leerUmd(umd, sizeof umd) || !*umd) { poner(true, "imagen sin version_umd.txt"); return 0; }
    const bool x2 = esX2(umd);
    // En un X2 "gpu" no fuerza: vale como "probar" (GPU sin prueba = draws colgados seguros con los drivers conocidos).
    if (!strcmp(fuerza, "gpu") && !x2) { unlink(PENDIENTE); unlink(CUELGUE); aDisco(); poner(false, "forzado por androidboot.sd_gpu=gpu"); return 0; }
    if (x2 && strcmp(fuerza, "probar") && strcmp(fuerza, "gpu")) { poner(true, "Snapdragon X2 (WSL#42101); SD_GPU=probar para probar un driver nuevo"); return 0; }
    const bool pide = !strcmp(fuerza, "probar") || !strcmp(fuerza, "gpu");   // las marcas antiguas no dicen el driver: quien pide probar, prueba
    int c = mismoTexto(CUELGUE, umd);
    if (c == 2 && pide) c = 0;
    if (c) { poner(true, c == 1 ? "un arranque anterior se colgó probando la GPU con este driver" : c == 2 ? "un arranque anterior se colgó probando la GPU (marca de una versión anterior)" : "marca de cuelgue ilegible"); return 0; }
    unlink(CUELGUE);   // de otro driver: se prueba de nuevo
    if (int m = mismoTexto(PENDIENTE, umd); m && !(m == 2 && pide)) {   // el arranque anterior no terminó la prueba con este driver (cuelgue del kernel): no se repite
        rename(PENDIENTE, CUELGUE); aDisco(); unlink(CACHE);
        poner(true, "la prueba anterior no terminó"); return 0;
    }
    // Marca (con el paquete del driver) antes de cargar el UMD y a disco: si el kernel se cuelga, el siguiente arranque la encuentra.
    // Pisa la de otro driver. En un X2, sin marca no se prueba: un draw colgado no debe poder repetirse.
    int fd = open(PENDIENTE, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    bool marca = fd >= 0 && write(fd, umd, strlen(umd)) == (ssize_t)strlen(umd) && fsync(fd) == 0;
    if (fd >= 0) close(fd);
    if (!aDisco() || !marca) {
        if (x2) { poner(true, "sin marca de prueba pendiente: el Snapdragon X2 no se prueba"); return 0; }
        SLOG(ANDROID_LOG_WARN, "sin marca de prueba pendiente (%s)", strerror(errno));
    }
    int tubo[2];
    if (pipe2(tubo, O_CLOEXEC | O_NONBLOCK)) { unlink(PENDIENTE); poner(true, "pipe falló"); return 0; }
    pid_t hijo = fork();
    if (hijo < 0) { unlink(PENDIENTE); poner(true, "fork falló"); return 0; }
    if (hijo == 0) _exit(prueba(tubo[1]));
    close(tubo[1]);
    int estado = 0; bool terminado = false;
    char etapa = 0;   // 0: clear por D3D12; 'c': clear bien, preparando EGL; 'd': draw enviado
    timespec t0; clock_gettime(CLOCK_MONOTONIC, &t0);
    for (;;) {
        pid_t r = waitpid(hijo, &estado, WNOHANG);
        char e;
        while (read(tubo[0], &e, 1) == 1) { etapa = e; clock_gettime(CLOCK_MONOTONIC, &t0); }   // cada etapa, su tiempo
        if (r == hijo) { terminado = true; break; }
        timespec t; clock_gettime(CLOCK_MONOTONIC, &t);
        if ((t.tv_sec - t0.tv_sec) * 1000 + (t.tv_nsec - t0.tv_nsec) / 1000000 >= LIMITE_MS) break;
        usleep(5000);
    }
    const char *motivo = "la GPU terminó el trabajo";
    const bool colgado = !terminado;
    if (colgado) {   // colgado: SIGKILL y hasta 1 s para recogerlo (en estado D del kernel puede no morir)
        kill(hijo, SIGKILL);
        for (int i = 0; i < 200 && !terminado; i++) { terminado = waitpid(hijo, &estado, WNOHANG) == hijo; if (!terminado) usleep(5000); }
        motivo = "la GPU no terminó el trabajo a tiempo";
        estado = SIGKILL;
    } else if (!saleBien(estado)) motivo = WIFSIGNALED(estado) ? "el controlador de GPU se cayó" : "la prueba de GPU falló";
    for (char e; read(tubo[0], &e, 1) == 1;) etapa = e;   // el hijo pudo avisar del draw entre la última lectura y su final
    bool ok = saleBien(estado);
    if (!ok) SLOG(ANDROID_LOG_WARN, "prueba de GPU: %s (estado 0x%x, etapa %d)", motivo, estado, etapa);
    // Clear bien y el draw no llegó a enviarse (EGL no se pudo preparar tan pronto, o su cargador abortó): la GPU no ha fallado;
    // vale el clear, como antes del dibujo. Solo con el hijo recogido (sin trabajo colgado en la GPU) y fuera del X2 (ahí el
    // clear no dice nada). shortcut: esa aprobación también se guarda en la caché; si aparece otra GPU donde el clear pase y el
    // draw no, y EGL no se pueda preparar aquí, grabar la caché solo con draw comprobado.
    if (!ok && etapa == 'c' && terminado && !x2) { ok = true; motivo = "clear bien; el dibujo no se pudo preparar"; }
    // Sin recoger al hijo la marca queda y el próximo arranque va directo a compatible. En un X2, cualquier fallo queda marcado
    // para este driver aunque el hijo muera: repetir un draw colgado puede tumbar Windows (WSL#42101).
    if (terminado && x2 && !ok) { rename(PENDIENTE, CUELGUE); aDisco(); unlink(CACHE); }
    else if (terminado) { unlink(PENDIENTE); aDisco(); }   // a disco: una marca que reapareciera tras un corte dejaría este driver en CPU
    poner(!ok, motivo);
    return 0;
}
