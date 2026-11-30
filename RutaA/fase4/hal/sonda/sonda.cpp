// Sonda de GPU (28/11): decide vendor.sd.gpu_cpu antes de que arranquen surfaceflinger y los HAL gráficos (vendor.sdgpu.rc,
// exec_start en post-fs-data). Snapdragon X2: el UMD de Qualcomm crea el dispositivo D3D12 pero el trabajo nunca termina
// (microsoft/WSL#42101); un cuelgue ahí dejaba Android sin pantalla. La prueba corre en un hijo con tiempo límite: dibuja un
// clear en una textura 64x64, la copia a un READBACK y espera la fence. OK -> gpu_cpu=0; fallo, cuelgue o caída -> gpu_cpu=1
// (Android dibuja con llvmpipe y el composer manda los cuadros por CPU).
// Uso: sdsonda [cpu|gpu]; sin argumento lee vendor.sd.gpu_force (el .rc lo copia de androidboot.sd_gpu del bootconfig: fuerza el
// modo y no prueba; así se prueba el compatible en un X1). Sin argumentos en la línea del servicio: init abortaba al expandir ${..:-}.
#include "../gralloc/comun.h"
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <sys/wait.h>
#include <time.h>

#define SLOG(p, ...) __android_log_print(p, "SurfaceDual", __VA_ARGS__)
constexpr char DIR[] = "/data/vendor/sdgpu", PENDIENTE[] = "/data/vendor/sdgpu/pendiente", CUELGUE[] = "/data/vendor/sdgpu/cuelgue";
constexpr char CACHE[] = "/data/vendor/sdgpu/cache", CACHE_TMP[] = "/data/vendor/sdgpu/cache.tmp";
constexpr int LIMITE_MS = 3000;

// Caché de la prueba (G4, 30/11): la prueba carga el UMD y bloquea init ~205 ms en cada arranque. Clave = UMD de la imagen +
// versión del driver de Windows y GPU (DXCore, sin cargar el UMD); "sdsonda ok" la graba solo tras un arranque completo con GPU
// (vendor.sdgpu.rc) y el arranque que la usa la borra: si ese arranque falla, el siguiente vuelve a probar.
static bool clave(char *k, size_t n) {
    char umd[256] = {};
    FILE *v = fopen("/vendor/lib64/wsl/version_umd.txt", "re");
    bool ok = v && fgets(umd, sizeof umd, v);
    if (v) fclose(v);
    umd[strcspn(umd, "\n")] = 0;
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
    return ok && snprintf(k, n, "%s %llx %x:%x:%x:%x\n", umd, (unsigned long long)drv, hw.vendorID, hw.deviceID, hw.subSysID, hw.revision) < (int)n;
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

// Corre en el hijo (carga el UMD y toca /dev/dxg). Devuelve 0 si la GPU terminó el trabajo y el píxel es el esperado.
static int prueba() {
    alarm(LIMITE_MS / 1000 + 1);   // por si el padre muriera antes: SIGALRM mata al hijo
    char k[512] = {};   // en el hijo: si DXCore se cuelga, lo cubre el mismo tiempo límite que la prueba
    // Caché de un solo uso: si no se pudo borrar (o el borrado no llega al disco), un cuelgue posterior la reutilizaría.
    if (clave(k, sizeof k) && cacheValida(k) && unlink(CACHE) == 0) {
        int dfd = open(DIR, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
        bool aDisco = dfd >= 0 && fsync(dfd) == 0; if (dfd >= 0) close(dfd);
        if (aDisco) { SLOG(ANDROID_LOG_INFO, "prueba de GPU desde la caché: %s", k); return 0; }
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
    return pixelesOk(m, m + 63 * 256) ? 0 : 15;
}

static void poner(bool cpu, const char *motivo) {
    __system_property_set("vendor.sd.gpu_cpu", cpu ? "1" : "0");
    __system_property_set("vendor.sd.vk", cpu ? "0" : "surfacedual");   // el .rc lo pasa a ro.hardware.vulkan (ICD fijo en graficos.sh, solo con VULKAN=1)
    __system_property_set("vendor.mesa.gallium.driver", cpu ? "llvmpipe" : "d3d12");   // con la variable puesta Mesa no cae al otro driver: si d3d12 falla se nota   // Mesa lo lee como GALLIUM_DRIVER (os_get_android_option)
    SLOG(cpu ? ANDROID_LOG_WARN : ANDROID_LOG_INFO, "gpu_cpu=%d (%s)", cpu, motivo);
}
static bool existe(const char *r) { return access(r, F_OK) == 0; }

int main(int argc, char **argv) {
    {   uint8_t a[256 * 64] = {}, ok[4] = {255, 0, 255, 255};   // autocomprobación de la comparación y del estado del hijo
        assert(!pixelesOk(a, a + 63 * 256));
        memcpy(a, ok, 4); memcpy(a + 63 * 256 + 63 * 4, ok, 4);
        assert(pixelesOk(a, a + 63 * 256) && saleBien(0) && !saleBien(SIGKILL) && !saleBien(1 << 8)); }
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
    if (!strcmp(fuerza, "gpu")) { unlink(PENDIENTE); unlink(CUELGUE); poner(false, "forzado por androidboot.sd_gpu=gpu"); return 0; }
    if (existe(CUELGUE)) { poner(true, "un arranque anterior se colgó probando la GPU; forzar gpu para repetir"); return 0; }
    if (existe(PENDIENTE)) {   // el arranque anterior no terminó la prueba (cuelgue del kernel): modo compatible sin repetirla
        rename(PENDIENTE, CUELGUE); unlink(CACHE);   // sin caché: al volver a "auto" se prueba de nuevo
        poner(true, "la prueba anterior no terminó"); return 0;
    }
    // Marca antes de cargar el UMD y a disco: si el kernel se cuelga, el siguiente arranque la encuentra.
    int fd = open(PENDIENTE, O_WRONLY | O_CREAT | O_CLOEXEC, 0600);
    if (fd >= 0) { fsync(fd); close(fd); int dfd = open(DIR, O_RDONLY | O_DIRECTORY | O_CLOEXEC); if (dfd >= 0) { fsync(dfd); close(dfd); } }
    else SLOG(ANDROID_LOG_WARN, "sin marca de prueba pendiente (%s)", strerror(errno));
    pid_t hijo = fork();
    if (hijo < 0) { unlink(PENDIENTE); poner(true, "fork falló"); return 0; }
    if (hijo == 0) _exit(prueba());
    int estado = 0; bool terminado = false;
    timespec t0; clock_gettime(CLOCK_MONOTONIC, &t0);
    for (;;) {
        pid_t r = waitpid(hijo, &estado, WNOHANG);
        if (r == hijo) { terminado = true; break; }
        timespec t; clock_gettime(CLOCK_MONOTONIC, &t);
        if ((t.tv_sec - t0.tv_sec) * 1000 + (t.tv_nsec - t0.tv_nsec) / 1000000 >= LIMITE_MS) break;
        usleep(5000);
    }
    const char *motivo = "la GPU terminó el trabajo";
    if (!terminado) {   // colgado: SIGKILL y hasta 1 s para recogerlo (en estado D del kernel puede no morir)
        kill(hijo, SIGKILL);
        for (int i = 0; i < 200 && !terminado; i++) { terminado = waitpid(hijo, &estado, WNOHANG) == hijo; if (!terminado) usleep(5000); }
        motivo = "la GPU no terminó el trabajo a tiempo";
        estado = SIGKILL;
    } else if (!saleBien(estado)) motivo = WIFSIGNALED(estado) ? "el controlador de GPU se cayó" : "la prueba de GPU falló";
    if (terminado) unlink(PENDIENTE);   // sin recogerlo, la marca queda: el próximo arranque va directo a compatible
    bool ok = saleBien(estado);
    if (!ok) SLOG(ANDROID_LOG_WARN, "prueba de GPU: %s (estado 0x%x)", motivo, estado);
    poner(!ok, motivo);
    return 0;
}
