import android.content.Context;
import android.content.ContextWrapper;
import android.hardware.display.DisplayManager;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.concurrent.Executor;

// Agente de sistema de SurfaceDual: los controles de Android (volumen, brillo, Wi-Fi) mueven los reales de Windows y
// Windows los mueve a ellos. Nada duplicado: Windows es la base. Lo arranca whpx_init como root, tras boot_completed y
// tras su autoconexión del Wi-Fi (desde ahí el agente es el único que enciende o apaga el Wi-Fi de Android):
//   CLASSPATH=/data/local/tmp/agente.dex app_process / Agente [host=10.0.3.2] [puerto=4449]
// Un solo canal TCP con el Visor (red del sistema, solo root pasa el cortafuegos). Líneas: "vol 0-100", "bri 0-100",
// "wifi on|off", "bt on|off" y "listo 1". Al conectar, Windows manda su estado y "listo"; hasta entonces Android no manda
// nada (barrera por sesión). Sin sondeo: Android avisa por binder (volumen absoluto del altavoz, oyentes de la pantalla y
// del Wi-Fi), Windows por sus eventos. API ocultas por reflexión (como scrcpy).
public class Agente {
    static final String TAG = "agente";
    static final Object cerrojo = new Object();  // protege todo lo de abajo
    static Socket sesion;                        // conexión actual con el Visor (null: sin conexión)
    static boolean sincronizado;                 // Windows ya mandó su estado en esta sesión
    static final LinkedHashMap<String, String> pendientes = new LinkedHashMap<>();   // cola acotada: el último valor por clave
    static long ultimoBri;                       // a lo más 5 brillos por segundo mientras se arrastra la barra
    static int volWindows = -1, briWindows = -1; // lo último que dijo u oyó Windows: su eco no se le devuelve
    static String wifiWindows = "", btWindows = "", ahorroWindows = "", clipWindows = "";
    static final String ASA = "/data/local/tmp/surfacedual_asa";
    static String asa = "";   // franja del asa del Panel Edge ("d,y0,y1" en píxeles de Android, u "off"): el visor no la toma como "Atrás"
    static volatile String giro = "";   // rotación real de Android (0-3): el visor gira con ella sus zonas de gestos
    static volatile boolean bloqueo;    // Windows bloqueado con Android delante: Android duerme, la música sigue
    static String isla = "off";   // rectángulo de la isla compacta ("x0,y0,x1,y1" en píxeles de Android): sus toques, el visor nos los da
    static boolean cargando;                     // Windows enchufado ("bat ...,on,...")
    static boolean gpsAndroid;                   // alguna app pide el GPS: Windows enciende su ubicación mientras dure
    static final int TOPE_CLIP = 256 * 1024;     // "clip <base64>": línea larga (igual que Enlace.cs); cortarla cierra la sesión
    static final int TOPE_RATON = 640;           // "raton e;e;...": hasta 32 eventos (F7/plan/escritorio_112_tandaFG.md §1); más largo se descarta
    static final String SHELL = "com.android.shell";
    static Object adm, altavoz;                  // AudioDeviceVolumeManager y el altavoz (virtio-snd sale como speaker)
    static Object dm;                            // DisplayManagerGlobal
    static Object wifi;                          // IWifiManager
    static final Executor directo = Runnable::run;   // los avisos llegan en hilos binder: se atienden ahí, sin bloquear

    public static void main(String[] a) throws Exception {
        if (a.length == 2 && a[0].equals("--traer")) { System.out.println("traer=" + traer(a[1])); return; }   // prueba desde adb
        // prueba desde adb (como shell, sin el puerto): --orden tareas | cerrar <pkg|*> | ajuste avion on ... (archivos en /data/local/tmp/files)
        if (a.length > 1 && a[0].equals("--orden")) { escritorio = enEscritorio(); System.out.println("orden=" + ejecutar(java.util.Arrays.copyOfRange(a, 1, a.length))); return; }
        if (a.length == 1 && a[0].equals("--ayudante")) { ayudante(); return; }
        if (a.length == 2 && a[0].equals("--tecla")) { System.out.println("tecla=" + tecla(Integer.parseInt(a[1]))); return; }   // prueba desde adb
        if (a.length == 1 && a[0].equals("--oir")) { oirUbicacion(); Thread.sleep(120000); return; }   // prueba desde adb: mirar logcat -s agente
        if (a.length == 2 && a[0].equals("--ventana")) { escritorio = enEscritorio(); ventana(a[1]); return; }   // prueba desde adb (modo escritorio puesto)
        if (a.length == 1 && a[0].equals("--autoprueba-escritorio")) { autopruebaEscritorio(); return; }
        if (a.length == 2 && a[0].equals("--raton")) {   // prueba desde adb (como shell): una línea "raton ..." del Visor
            dm = Class.forName("android.hardware.display.DisplayManagerGlobal").getMethod("getInstance").invoke(null); escritorio = enEscritorio(); raton(a[1], 0); return; }
        if (a.length == 1 && a[0].equals("--vigilar")) { oirVentanas(); vigilarTareas(); Thread.sleep(3600000); return; }   // prueba desde adb: mirar logcat -s agente
        boolean servidor = a.length > 0 && a[0].equals("--escuchar");
        String host = servidor ? "" : (a.length > 0 ? a[0] : "10.0.3.2");
        int puerto = a.length > 1 ? Integer.parseInt(a[1]) : 4449;
        // Puerto abierto ya (las conexiones esperan en la cola del sistema): el Visor no cae en su reintento mientras corren los sh de abajo (29/11).
        java.net.ServerSocket pre = null;
        if (servidor) try { pre = new java.net.ServerSocket(puerto); } catch (IOException e) { Log.w(TAG, "puerto: " + e.getMessage()); }   // si falla, el bucle de abajo reintenta
        try { String g = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(ASA)), StandardCharsets.US_ASCII).trim(); if (g.matches("off|[di],[0-9]{1,5},[0-9]{1,5}")) asa = g; }
        catch (IOException ignored) { }   // primera vez: aún no hay asa
        try { if (lectura()) lectura(false); } catch (Exception e) { Log.w(TAG, "lectura al arrancar", e); }   // murió con el modo puesto: nada se queda pegado
        // Apps compiladas a código nativo (AOT "speed"): esta imagen las trae en "verify" y la 1.ª apertura iba más lenta
        // (medido 16/11: 316 apps en 144 s). Compila solo lo nuevo (lo ya compilado se salta) y solo con Windows enchufado
        // tras 2 min seguidos con el cargador (la revisión lo marcó como gasto de batería); si no, espera al cargador.
        // App por app (no "-a"): al desenchufar se para entre una y otra y sigue donde iba al volver el cargador.
        Thread aot = new Thread(() -> { try {
            String[] apps = null;
            for (int i = 0; apps == null || i < apps.length; ) {
                for (boolean sigue = false; !sigue; ) {
                    synchronized (cerrojo) { while (!cargando) cerrojo.wait(); }
                    Thread.sleep(120000);
                    synchronized (cerrojo) { sigue = cargando; }
                }
                if (apps == null) apps = sh("cmd package list packages").split("\n");
                for (boolean sigue = true; sigue && i < apps.length; i++) {
                    String app = apps[i].trim().replaceFirst("^package:", "");
                    if (app.matches("[A-Za-z0-9_.]+"))
                        try { sh("cmd package compile -m speed " + app, 600); } catch (IOException e) { Log.w(TAG, "aot " + app + ": " + e.getMessage()); }
                    synchronized (cerrojo) { sigue = cargando; }
                }
            }
            Log.i(TAG, "aot terminado");
        } catch (Exception e) { Log.w(TAG, "aot", e); } });
        aot.setDaemon(true); aot.setPriority(Thread.MIN_PRIORITY); aot.start();
        // Ventanas libres de Android 17 (desktop windowing): sin estas dos, WM Shell responde "Not implemented". Surten efecto al reiniciar.
        // Paneles del launcher (isla, ajustes rápidos, notificaciones): superponerse, escribir brillo/giro y leer avisos.
        // SYSTEM_APPLICATION_OVERLAY: la Barra sigue visible con Ajustes delante (Ajustes oculta las superposiciones que no la tienen; F7/plan/escritorio_112_tandaBE.md, S7).
        sh("appops set com.surfacedual.launcher SYSTEM_ALERT_WINDOW allow; appops set com.surfacedual.launcher SYSTEM_APPLICATION_OVERLAY allow; appops set com.surfacedual.launcher WRITE_SETTINGS allow; cmd notification allow_listener com.surfacedual.launcher/com.surfacedual.launcher.IslaOyente; settings put secure secure_overlay_settings 1");   // último: Ajustes de Android ya no oculta los paneles (16/11)
        // Launcher (17/11): leer el fondo para difuminarlo e imágenes para elegir fondo, poner widgets sin preguntar (YouTube Music
        // bajo el reloj) y tema oscuro de Android por omisión UNA vez (después manda la opción "Tema oscuro" del launcher).
        // La isla ya no usa accesibilidad (Centro de seguridad avisaba "acceso total"): se quita la entrada que dejaron versiones
        // anteriores, sin tocar otros servicios del usuario.
        sh("appops set com.surfacedual.launcher ACCESS_RESTRICTED_SETTINGS default; s=$(settings get secure enabled_accessibility_services); "
                + "case \"$s\" in *IslaAccesibilidad*) n=$(echo \"$s\" | tr ':' '\n' | grep -v IslaAccesibilidad | paste -sd: -); "
                + "if [ -n \"$n\" ]; then settings put secure enabled_accessibility_services \"$n\"; else settings delete secure enabled_accessibility_services; settings put secure accessibility_enabled 0; fi;; esac");
        // Modo compatible (vendor.sd.gpu_cpu=1, pantalla 1920x1280): densidad 213 = mismos dp que 2880x1920 a 320, y animaciones a la mitad
        // (solo si estaban de fábrica; el modo lectura las pone a 0 y las restaura él). Fuera del modo se deshace lo puesto aquí.
        try { sh("c=$(wm density | sed -n \"s/^Override density: //p\"); k=\"window_animation_scale transition_animation_scale animator_duration_scale\"; "
                + "if [ \"$(getprop vendor.sd.gpu_cpu)\" = 1 ]; then [ \"$c\" = 213 ] || wm density 213; for s in $k; do case \"$(settings get global $s)\" in null|1|1.0) settings put global $s 0.5;; esac; done; "
                + "else [ \"$c\" = 213 ] && wm density reset; for s in $k; do [ \"$(settings get global $s)\" = 0.5 ] && settings delete global $s; done; fi; true");
        } catch (Exception e) { Log.w(TAG, "modo compatible", e); }
        sh("appops set com.surfacedual.launcher MANAGE_EXTERNAL_STORAGE allow; appwidget grantbind --package com.surfacedual.launcher --user 0; "
                + "[ \"$(settings get secure surfacedual_tema)\" = null ] && { cmd uimode night yes; settings put secure surfacedual_tema 1; }; "
                + "[ \"$(settings get secure enabled_print_services)\" = null ] && settings put secure enabled_print_services com.surfacedual.launcher/com.surfacedual.launcher.Imprimir");
        // 29/11: en Android 17 "cmd appwidget" no tiene comandos (grantbind no hacía nada) y el widget de YouTube Music no salía solo: se concede por binder.
        try { Object w = servicio("appwidget", "com.android.internal.appwidget.IAppWidgetService");
            w.getClass().getMethod("setBindAppWidgetPermission", String.class, int.class, boolean.class).invoke(w, "com.surfacedual.launcher", 0, true);
        } catch (Throwable e) { Log.w(TAG, "grantbind", e); }
        // Circle to Search (17/11): Android apaga los dos "assist" en cada arranque, y también DESPUÉS de boot_completed
        // (medido 17/11: puestos a 1 aquí, a los 30 s valían 0): se ponen ahora y otra vez a los 40 s. "panel circulo" los repone.
        Thread asistente = new Thread(() -> { try {
            for (int i = 0; i < 2; i++) {
                sh("settings put secure assist_screenshot_enabled 1; settings put secure assist_structure_enabled 1; settings put secure search_all_entrypoints_enabled 1");
                Thread.sleep(40000);
            }
        } catch (Exception e) { Log.w(TAG, "asistente", e); } });
        asistente.setDaemon(true); asistente.start();
        sh("settings put global enable_freeform_support 1 && settings put global force_resizable_activities 1 && settings put global override_desktop_mode_features 1 && setprop persist.wm.debug.desktop_mode_enforce_device_restrictions false");
        try { escritorio = enEscritorio(); } catch (Exception e) { Log.w(TAG, "escritorio al arrancar", e); }   // el modo de la pantalla sobrevive a reiniciar el agente
        if (!servidor) {
            Thread lapiz = new Thread(() -> pluma(host));
            lapiz.setDaemon(true);
            lapiz.start();
        }
        // Si se reinicia system_server o audioserver, los registros de abajo mueren con él: salir, whpx_init relanza el agente
        for (String s : new String[] { "audio", "media.audio_policy" })
            for (int i = 0; ; i++) {   // recién arrancado, el servicio puede no estar publicado aún
                IBinder b = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, s);
                if (b != null) { b.linkToDeath(() -> System.exit(1), 0); break; }
                if (i == 60) System.exit(1);
                Thread.sleep(1000);
            }
        dm = Class.forName("android.hardware.display.DisplayManagerGlobal").getMethod("getInstance").invoke(null);
        wifi = servicio("wifi", "android.net.wifi.IWifiManager");
        // Avisos de Android (los observadores de Settings no sirven aquí: ContentService exige un proceso de app)
        DisplayManager.DisplayListener brillo = new DisplayManager.DisplayListener() {
            public void onDisplayAdded(int id) { }
            public void onDisplayRemoved(int id) { }
            public void onDisplayChanged(int id) { if (id == 0) brilloCambio(); }
        };
        dm.getClass().getMethod("registerDisplayListener", DisplayManager.DisplayListener.class, Executor.class, long.class, String.class, boolean.class)
            .invoke(dm, brillo, directo, 256L /* INTERNAL_EVENT_FLAG_DISPLAY_BRIGHTNESS_CHANGED */, "com.android.shell", true);
        wifi.getClass().getMethod("addWifiStateChangedListener", Class.forName("android.net.wifi.IWifiStateChangedListener"))
            .invoke(wifi, oyente("android.net.wifi.IWifiStateChangedListener", d -> wifiCambio()));
        try { oirUbicacion(); } catch (Exception e) { Log.w(TAG, "ubicación", e); }
        try { oirPrivacidad(); } catch (Exception e) { Log.w(TAG, "privacidad", e); }
        try { oirVentanas(); } catch (Throwable e) { Log.w(TAG, "ventanas", e); }
        try { vigilarTareas(); } catch (Throwable e) { Log.w(TAG, "vigilante", e); }
        reconciliar(); anunciarEscritorio(true);   // tras reiniciar o caerse a medias; el launcher pudo preguntar "estado" antes de esta lectura (medido 5/12: barra de tableta con la pantalla en freeform)
        if (!escritorio) olvidarVentanas();   // arranque en tableta: ninguna app abre en la ventana de la última sesión de escritorio (fallo E1)
        try { oirGiro(); } catch (Throwable e) { Log.w(TAG, "giro", e); }
        alAyudante(null);   // el oyente del portapapeles de Android vive desde ya
        Thread d = new Thread(Agente::dividir);
        d.setDaemon(true);
        d.start();
        Thread t = new Thread(Agente::escritor);
        t.setDaemon(true);
        t.start();
        if (servidor) {
            for (;;) {
                try (java.net.ServerSocket ss = pre != null ? pre : new java.net.ServerSocket(puerto)) {
                    pre = null;
                    for (;;) {
                        Socket s = ss.accept();
                        String gw = puertaEnlace(), ip = s.getInetAddress().getHostAddress();
                        if (ip.startsWith("::ffff:")) ip = ip.substring(7);
                        if (gw.isEmpty() || !ip.equals(gw)) { Log.w(TAG, "rechazado " + ip + " != " + gw); s.close(); continue; }
                        Log.i(TAG, "sesión desde " + ip);
                        synchronized (cerrojo) {
                            if (sesion != null) try { sesion.close(); } catch (IOException ignored) { }
                            sesion = s; sincronizado = false; pendientes.clear();
                        }
                        int yo = nuevaSesionRaton();   // al aceptar, no al arrancar el hilo: un lector viejo que arranque tarde no invalida la nueva
                        new Thread(() -> atenderSesion(s, yo)).start();
                    }
                } catch (IOException e) { Log.w(TAG, "servidor: " + e.getMessage()); }
                Thread.sleep(5000);
            }
        }
        long espera = 5000;
        for (;;) {
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress(host, puerto), 3000);   // slirp deja el connect ~2 min en SYN_SENT si Windows no escucha
                espera = 5000;
                synchronized (cerrojo) { sesion = s; sincronizado = false; pendientes.clear(); }
                Log.i(TAG, "conectado a " + host + ":" + puerto);
                atenderSesion(s, nuevaSesionRaton());
            } catch (IOException e) { }
            synchronized (cerrojo) { if (sesion == s) sesion = null; sincronizado = false; pendientes.clear(); }
            try { s.close(); } catch (IOException e) { }
            // sin Visor: 5, 10 y luego 15 s; en modo Windows Android está suspendido y no reintenta; al volver, sincroniza en segundos
            Thread.sleep(espera);
            espera = Math.min(espera * 2, 15000);
        }
    }

    // Lectura acotada por bytes (nada se acumula sin tope): una línea de más de 64 que no sea "clip" ni "raton" se descarta entera;
    // un "clip" de más de TOPE_CLIP corta la sesión. En el registro solo va la clave (ni portapapeles ni ubicación).
    static void atenderSesion(Socket s, int yo) {
        try {
            java.io.InputStream in = new java.io.BufferedInputStream(s.getInputStream());
            java.io.ByteArrayOutputStream l = new java.io.ByteArrayOutputStream();
            boolean descartar = false; int tope = 64;   // tope de esta línea: se decide al llegar al byte 65
            for (int b; (b = in.read()) >= 0; ) {
                if (b == '\n') {
                    String t = l.toString("UTF-8");
                    if (!descartar && t.startsWith("rueda ")) try { rueda(t.trim()); } catch (Exception e) { Log.w(TAG, "rueda", e); }
                    else if (!descartar && t.startsWith("raton ")) try { raton(t.trim(), yo); } catch (Exception e) { Log.w(TAG, "raton", e); }   // como la rueda: sin la cola de órdenes
                    else if (!descartar) { final int g = t.startsWith("escritorio ") ? pedidosEscritorio.incrementAndGet() : 0;   // la intención cuenta al llegar, no al salir de la cola
                        HUECOS.acquireUninterruptibly(); ORDENES.execute(() -> { try { if (g == 0) aplicar(t.trim()); else if (g == pedidosEscritorio.get()) { genLinea = g; aplicar(t.trim()); } else Log.i(TAG, "escritorio: sustituida en la cola"); } catch (Exception e) { Log.w(TAG, "fallo al aplicar " + t.split(" ")[0], e); } finally { HUECOS.release(); } }); }
                    l.reset(); descartar = false; tope = 64;
                } else if (!descartar) {
                    l.write(b);
                    if (l.size() == 65) { String c = l.toString("UTF-8"); tope = c.startsWith("clip ") ? TOPE_CLIP + 5 : c.startsWith("raton ") ? TOPE_RATON : 64; }
                    if (l.size() > tope) { if (tope == TOPE_CLIP + 5) break; descartar = true; }
                }
            }
        } catch (IOException e) { }
        finally {
            synchronized (cerrojo) { if (sesion == s) { sesion = null; sincronizado = false; pendientes.clear(); } }
            synchronized (cerrojoRaton) { if (sesionRaton == yo) soltarRaton(); }   // sin Visor no llegaría el "soltar" ni el "fuera"; una sesión ya sustituida no toca lo de la nueva
            try { s.close(); } catch (IOException e) { }
            // Siempre: si ya hubiera otra sesión con su tira, su siguiente mover/soltar la vuelve a abrir (selector pone el empezar); sin cancelar, una tira vieja quedaría abierta.
            ORDENES.execute(() -> { alAyudante("sinloc"); selector("cancelar,0"); });   // sin visor no llega el "soltar": la tira no se cierra sola; en la cola, tras las ubicaciones pendientes; sin Windows no llegan ubicaciones: fuera el proveedor de prueba
        }
    }

    // Android guarda la ruta por omisión en una tabla por red (medido: "default via 172.25.32.1 dev eth0 table 1005"), no en
    // la principal que muestra /proc/net/route: se pregunta a todas las tablas.
    static String puertaEnlace() {
        try {
            Process p = new ProcessBuilder("/system/bin/ip", "-4", "route", "show", "table", "all").redirectErrorStream(true).start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.US_ASCII))) {
                for (String l; (l = r.readLine()) != null; ) {
                    String[] c = l.trim().split("\\s+");
                    if (c.length > 4 && c[0].equals("default") && c[1].equals("via") && c[3].equals("dev") && c[4].startsWith("eth")) return c[2];
                }
            } finally { p.destroy(); }
        } catch (Exception e) { Log.w(TAG, "puertaEnlace", e); }
        return "";
    }


    static void pluma(String host) {
        long espera = 5000;
        for (;;) {
            Process puente = null;
            try (Socket s = new Socket()) {
                s.setTcpNoDelay(true);
                s.connect(new InetSocketAddress(host, 4451), 3000);
                espera = 5000;
                puente = new ProcessBuilder("/data/local/tmp/surfacedual-pen").redirectError(ProcessBuilder.Redirect.INHERIT).start();
                Process proceso = puente;
                Thread supervisor = new Thread(() -> {
                    try { proceso.waitFor(); s.close(); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    catch (IOException e) { }
                });
                supervisor.setDaemon(true);
                supervisor.start();
                try (java.io.OutputStream destino = puente.getOutputStream()) {
                    java.io.DataInputStream entrada = new java.io.DataInputStream(s.getInputStream());
                    byte[] muestra = new byte[16];
                    for (;;) { entrada.readFully(muestra); destino.write(muestra); destino.flush(); }
                }
            } catch (IOException e) { Log.w(TAG, "pluma: " + e.getMessage()); }
            finally {
                if (puente != null) {
                    try {
                        puente.getOutputStream().close();
                        if (!puente.waitFor(1, java.util.concurrent.TimeUnit.SECONDS)) puente.destroyForcibly();
                    } catch (IOException e) { puente.destroyForcibly(); }
                    catch (InterruptedException e) { puente.destroyForcibly(); Thread.currentThread().interrupt(); return; }
                }
            }
            try { Thread.sleep(espera); } catch (InterruptedException e) { return; }
            espera = Math.min(espera * 2, 15000);
        }
    }

    // Las órdenes, en su orden y en su hilo: las hay de cientos de ms (cmd battery, dumpsys) y la rueda no puede esperarlas. Con tope: si se atascan, espera la lectura.
    static final java.util.concurrent.ExecutorService ORDENES = java.util.concurrent.Executors.newSingleThreadExecutor();
    static final java.util.concurrent.Semaphore HUECOS = new java.util.concurrent.Semaphore(64);
    // Windows -> Android.
    static void aplicar(String l) throws Exception {
        String[] p = l.split(" ");
        if (p.length != 2) return;
        if (p[0].equals("listo")) {
            // Modo lectura: al ocultar Android Windows restaura su ahorro y al volver manda "ahorro off" (justo antes de "listo"): se repide.
            synchronized (cerrojoLectura) {   // un "lectura off" a la vez no deja el ahorro repedido sin respaldo
                boolean lec = lectura();
                synchronized (cerrojo) { sincronizado = true; encolar("gps", gpsAndroid ? "on" : "off"); if (!asa.isEmpty()) encolar("asa", asa); encolar("isla", isla); if (!giro.isEmpty()) encolar("giro", giro);
                    encolar("lectura", lec ? "on" : "off");   // el visor: 60 Hz y EcoQoS ampliado solo con el modo puesto
                    encolar("escritorio", escritorio ? "1" : "0");   // el visor: rutas de teclas del modo escritorio
                    if (lec) { ahorroWindows = "on"; encolar("ahorro", "on"); } }
                if (lec) sh("cmd power set-mode 1");
            }
        } else if (p[0].equals("clip") && p[1].length() <= TOPE_CLIP && p[1].matches("[A-Za-z0-9+/=]+")
                || p[0].equals("loc") && p[1].matches("-?[0-9]{1,3}\\.[0-9]{1,8},-?[0-9]{1,3}\\.[0-9]{1,8},[0-9]{1,6}")) {
            // Los atiende el ayudante con uid shell: ClipboardService solo deja leer en segundo plano a quien tiene
            // READ_CLIPBOARD_IN_BACKGROUND, root no (desensamblado de services.jar, 17/11); la ubicación simulada, igual.
            if (p[0].equals("clip")) synchronized (cerrojo) { clipWindows = p[1]; pendientes.remove("clip"); }
            alAyudante(l);
        } else if ((p[0].equals("impreso") || p[0].equals("imprerror")) && p[1].matches("[0-9a-f]{12}")) {
            alLauncher("impreso", p[1] + (p[0].equals("impreso") ? " ok" : " error"));   // Windows ya mando el trabajo a su cola (o no pudo)
        } else if (p[0].equals("impresoras") && p[1].matches("[0-9a-f]{12}")) {
            if (lectores.tryAcquire()) new Thread(() -> {
                try {
                    String t = leerInterc(p[1], "impresoras.txt", 4096);
                    if (t != null && t.matches("[^\\x00-\\x09\\x0b-\\x1f\\x7f|=]{1,100}(\\n[^\\x00-\\x09\\x0b-\\x1f\\x7f|=]{1,100}){0,19}")) alLauncher("impresoras", t);
                } catch (Exception e) { Log.w(TAG, "impresoras", e); }
                finally { lectores.release(); }
            }).start();
        } else if (p[0].equals("continuar") && p[1].matches("[0-9a-f]{12}")) {
            // "Continuar aqui": Windows dejo el URL en Intercambio/<id>/url.txt; se valida aqui y el launcher enseña la pastilla (Continuar.java).
            if (lectores.tryAcquire()) new Thread(() -> {
                try {
                    String u = leerInterc(p[1], "url.txt", 2000);
                    if (u != null && u.matches("https?://[^\\s\\x00-\\x1f\\x7f/?#@]{1,300}([/?#][^\\s\\x00-\\x1f\\x7f]*)?")) alLauncher("continuar", u);
                    new java.io.File(RAIZ_INTERC + "/" + p[1], "url.txt").delete();   // ya leido: no queda el URL en el disco de Windows
                } catch (Exception e) { Log.w(TAG, "continuar", e); }
                finally { lectores.release(); }
            }).start();
        } else if ((p[0].equals("clipimg") || p[0].equals("clipfiles")) && p[1].matches("[0-9a-f]{12}")) {
            synchronized (cerrojo) { clipWindows = ""; }   // un solo estado: el mismo texto copiado despues vuelve a pasar
            alAyudante(l);   // imagen/archivos del portapapeles de Windows: el id apunta a Intercambio\<id> (ver Enlace.cs)
        } else if (p[0].equals("isla") && p[1].matches("toque,[0-9]{1,5}|mantener|izq|der|arriba|abajo")) {
            alLauncher("isla", "gesto " + p[1]);   // toque en la isla compacta que tomó el visor (SystemUI no lo deja pasar)
        } else if (p[0].equals("despierta") && p[1].equals("1")) {
            // Android vuelve de la pausa de la VM: la conexión de push de Google (mtalk, 5228-5230) murió durante la pausa y GMS
            // esperaba ~60 s a su latido para notarlo (medido 17/11: avisos 61 s tarde). Cortada, GMS se reconecta al momento.
            // ss directo y no por sh: sh pasa al dominio shell, que no puede abrir sock_diag (medido 17/11: Permission denied).
            new Thread(() -> { try {
                java.io.File salida = java.io.File.createTempFile("ss_k", ".txt", new java.io.File("/data/local/tmp"));
                try {
                    Process pr = new ProcessBuilder("/system/bin/ss", "-K", "-tn", "dport", "=", ":5228", "or", "dport", "=", ":5229", "or", "dport", "=", ":5230")
                        .redirectErrorStream(true).redirectOutput(salida).start();
                    int rc = pr.waitFor(5, java.util.concurrent.TimeUnit.SECONDS) ? pr.exitValue() : -1;
                    String t = new String(java.nio.file.Files.readAllBytes(salida.toPath()), StandardCharsets.UTF_8).replaceAll("\\s+", " ").trim();
                    Log.i(TAG, "despierta: ss=" + rc + " " + t.substring(0, Math.min(300, t.length())));   // lo cortado (o el error)
                } finally { salida.delete(); }
            } catch (Throwable e) { Log.w(TAG, "despierta: " + e); } }).start();
            // La pausa no cuenta en elapsedRealtime: la hora de red que guarda Android (currentNetworkTimeClock, time_detector) se quedaba
            // atrasada lo que duró la pausa (255 s medidos el 2/12; F7/plan/widevine_100.md). Se vuelve a pedir (un paquete NTP).
            new Thread(() -> { try {
                for (int i = 0; i < 3 && !sh("cmd network_time_update_service force_refresh").contains("true"); i++) Thread.sleep(10000);   // la red puede tardar en volver
            } catch (Throwable e) { Log.w(TAG, "despierta: hora " + e); } }).start();
        } else if (p[0].equals("rot") && p[1].matches("0|90|180|270")) {
            // Giro de Windows (sensor de la Surface): Android no tiene acelerómetro en la VM. Con "Girar" de Android encendido se
            // pone la rotación y se deja en libre (sin sensor, libre conserva la última); apagado, Android no gira (como un Pixel).
            int giroPedido = Integer.parseInt(p[1]) / 90;
            String res = sh("s=$(settings get system accelerometer_rotation); [ \"$s\" = 0 ] && echo fijo || { cmd window user-rotation lock " + giroPedido
                    + " && settings put system accelerometer_rotation 1; echo r" + giroPedido + "; }").trim();
            Log.i(TAG, "rot " + p[1] + " -> " + res);
        } else if (p[0].equals("vol")) {
            int v = Math.max(0, Math.min(100, Integer.parseInt(p[1])));
            synchronized (cerrojo) { volWindows = v; pendientes.remove("vol"); }   // lo de Windows manda: fuera lo viejo en cola
            alLauncher("isla", "volwin");   // la isla no enseña su aviso de volumen: Windows ya enseña el suyo
            if (adm == null) volumenAbsoluto(v);
            else adm.getClass().getMethod("notifyAbsoluteVolumeChanged", info().getClass(), altavoz.getClass()).invoke(adm, info(v), altavoz);
            // AudioService solo da escala completa a los HDMI con volumen absoluto (desensamblado de services.jar, 15/11); al
            // altavoz se lo dice este aviso directo a audioserver: la música sale a 0 dB salvo en 0 (medido: pico 0,12 en el
            // índice 5 y en el 15; sin él, 0,006 en el 5). Se repite en cada cambio: es idempotente y barato.
            int rc = (int) Class.forName("android.media.AudioSystem").getMethod("setDeviceAbsoluteVolumeEnabled", int.class, String.class, boolean.class, int.class)
                .invoke(null, 2 /* AUDIO_DEVICE_OUT_SPEAKER */, "", true, 3 /* STREAM_MUSIC */);
            if (rc != 0) Log.w(TAG, "audioserver no aceptó el volumen absoluto: " + rc);
        } else if (p[0].equals("bri")) {
            int v = Math.max(0, Math.min(100, Integer.parseInt(p[1])));
            synchronized (cerrojo) { briWindows = v; pendientes.remove("bri"); }
            Object bi = dm.getClass().getMethod("getBrightnessInfo", int.class).invoke(dm, 0);
            float min = bi.getClass().getField("brightnessMinimum").getFloat(bi), max = bi.getClass().getField("brightnessMaximum").getFloat(bi);
            float lin = (float) Class.forName("com.android.internal.display.BrightnessUtils").getMethod("convertGammaToLinear", float.class).invoke(null, v / 100f);
            dm.getClass().getMethod("setBrightness", int.class, float.class).invoke(dm, 0, min + lin * (max - min));
        } else if (p[0].equals("wifi") && (p[1].equals("on") || p[1].equals("off"))) {
            synchronized (cerrojo) { wifiWindows = p[1]; pendientes.remove("wifi"); }
            // cmd wifi queda registrado como com.android.shell: wifiLlamador sabe que no fue el usuario
            if (!p[1].equals(wifiEstado())) sh("cmd wifi set-wifi-enabled " + (p[1].equals("on") ? "enabled" : "disabled"));
        }
        else if (p[0].equals("idioma") && p[1].matches("[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*")) {
            // Idioma de Windows: el mismo camino que Ajustes (LocalePicker -> updatePersistentConfiguration), solo si cambia
            Object am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
            Object conf = am.getClass().getMethod("getConfiguration").invoke(am);
            android.os.LocaleList ls = ((android.content.res.Configuration) conf).getLocales();
            String actual = ls.isEmpty() ? "" : ls.get(0).toLanguageTag();
            if (!actual.equals(p[1])) {
                Class.forName("com.android.internal.app.LocalePicker").getMethod("updateLocales", android.os.LocaleList.class)
                    .invoke(null, android.os.LocaleList.forLanguageTags(p[1]));
                Log.i(TAG, "idioma " + actual + " -> " + p[1]);
            }
        } else if (p[0].equals("zona") && p[1].matches("[A-Za-z0-9_+/-]{1,64}")) {
            // Zona de Windows: la detección automática de Android se apaga siempre (si no, su ubicación simulada la cambia
            // a Los Ángeles después) y la zona se pone como si el usuario la eligiera en Ajustes, solo si cambia
            sh("cmd time_zone_detector set_auto_detection_enabled false");
            Object v = Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, "persist.sys.timezone");
            if (!p[1].equals(v)) {
                sh("cmd time_zone_detector suggest_manual_time_zone --zone_id " + p[1]);
                Log.i(TAG, "zona " + v + " -> " + p[1]);
            }
        } else if (p[0].equals("bat") && p[1].matches("[0-9]{1,3},(on|off),(charging|discharging|not-charging|full)")) {
            // Batería de Windows (VM de Hyper-V: sin batería virtual). Como el usuario no la ve cambiar a menudo, por cmd basta.
            String[] b = p[1].split(",");
            int nivel = Math.min(100, Integer.parseInt(b[0]));
            int estado = b[2].equals("charging") ? 2 : b[2].equals("discharging") ? 3 : b[2].equals("not-charging") ? 4 : 5;
            sh("cmd battery set ac " + (b[1].equals("on") ? 1 : 0) + "; cmd battery set level " + nivel + "; cmd battery set status " + estado);
            synchronized (cerrojo) { cargando = b[1].equals("on"); cerrojo.notifyAll(); }
        } else if (p[0].equals("ahorro") && (p[1].equals("on") || p[1].equals("off"))) {
            // Ahorro de energía de Windows -> modo de ahorro de batería de Android (cmd power set-mode: 1 = ahorro).
            synchronized (cerrojo) { ahorroWindows = p[1]; pendientes.remove("ahorro"); }
            sh("cmd power set-mode " + (p[1].equals("on") ? 1 : 0));
        } else if (p[0].equals("flotar")) {
            flotar();
        } else if (p[0].equals("split")) {
            split();
        } else if (p[0].equals("linea") && p[1].matches("mantener|suelta")) {
            alLauncher("linea", p[1]);
        } else if (p[0].equals("apagar") && p[1].equals("ya")) {
            // Apagado de verdad (20/11): por Hyper-V (hv_utils) Android se apagaba casi en frío, sin cerrar apps ni desmontar /data
            // ("userdata was not cleanly shutdown" en cada arranque; tras muchos apagados, /data dañado y Android sin arrancar; y en
            // un probador, pantallas azules de dxgmms2 al soltar la GPU con trabajo en vuelo). Igual que "Apagar" del menú de Android.
            Object pm = servicio("power", "android.os.IPowerManager");
            pm.getClass().getMethod("shutdown", boolean.class, String.class, boolean.class).invoke(pm, false, "surfacedual", false);
        } else if (p[0].equals("bloqueo") && p[1].matches("[01]")) {
            // Windows bloqueado (botón de encendido) con Android delante: Android duerme (su pantalla de bloqueo, con la música)
            // y la VM sigue para que suene. Sin audio un rato, se pide al visor pausar la VM (batería).
            bloqueo = p[1].equals("1");
            if (bloqueo) vigilarReposo();
        } else if (p[0].equals("panel") && p[1].equals("circulo")) {
            alLauncher("linea", "disparo");
            // Mantener pulsada la línea de abajo (lo detecta el visor) = Circle to Search nativo.
            // Primero la tecla; los dos ajustes "assist" (Android los apaga a veces) se reponen después, en otro hilo (cts_propuesta P2).
            if (!tecla(android.view.KeyEvent.KEYCODE_CONTEXTUAL_SEARCH)) sh("input keyevent KEYCODE_CONTEXTUAL_SEARCH");   // ~0,3 s más lento
            Log.i(TAG, "circulo");
            new Thread(() -> { try { sh("settings put secure assist_screenshot_enabled 1; settings put secure assist_structure_enabled 1"); } catch (Exception e) { Log.w(TAG, "circulo: " + e); } }).start();
        } else if (p[0].equals("panel") && p[1].equals("gemini")) {
            // Tecla Copilot = el asistente por defecto en su capa (como mantener el botón de encendido): KEYCODE_ASSIST -> PhoneWindowManager
            // launchAssistAction -> VoiceInteractionService elegido (aquí Gemini en la app de Google). Sin asistente, la app Gemini.
            new Thread(() -> { try {
                String asistente = sh("settings get secure assistant").trim();
                if ((asistente.isEmpty() || asistente.equals("null") || !tecla(android.view.KeyEvent.KEYCODE_ASSIST)) && !abrir("com.google.android.apps.bard")) abrir("com.google.android.googlequicksearchbox");
            } catch (Exception e) { Log.w(TAG, "gemini: " + e); } }).start();
        } else if (p[0].equals("selector") && p[1].matches("(empezar|mover|soltar|cancelar),-?[0-9]{1,2}(;(empezar|mover|soltar|cancelar),-?[0-9]{1,2})?")) {
            for (String v : p[1].split(";")) selector(v);   // tres dedos a los lados en el trackpad (la tira la dibuja el launcher); el visor puede juntar un final con lo siguiente
        } else if (p[0].equals("escritorio") && p[1].matches("[01]")) {
            escritorio(p[1].equals("1"), genLinea);   // Bandeja ("Modo escritorio Android" / quitar el teclado) por el Visor (generación contada al leerla)
        } else if (p[0].equals("ventana") && p[1].matches("(izq|der|max|abajo|escritorio|cerrar|disenos)(;(izq|der|max|abajo|escritorio|cerrar|disenos)){0,3}")) {
            for (String v : p[1].split(";")) ventana(v);   // el Visor junta hasta 4 seguidas (Alt+F4 dos veces = dos cierres); fuera del modo, nada
        } else if (p[0].equals("pellizco") && p[1].matches("0\\.[0-9]{1,3}")) {
            // Pellizco claro (juntar) en el trackpad: solo un aviso al launcher; Android no hace zoom con él.
            if (!difundir(new android.content.Intent("com.surfacedual.launcher.PELLIZCO").setClassName("com.surfacedual.launcher", "com.surfacedual.launcher.OrdenPanel").putExtra("escala", Float.parseFloat(p[1])), "pellizco"))
                sh("cmd activity broadcast --receiver-foreground -a com.surfacedual.launcher.PELLIZCO -n com.surfacedual.launcher/.OrdenPanel --ef escala " + p[1]);   // valor ya validado
        } else if (p[0].equals("panel") && p[1].equals("apps")) {
            ventanaApps();   // toque de tres dedos en el trackpad
        } else if (p[0].equals("panel") && p[1].equals("inicio")) {
            // Tecla Windows sola: al inicio; si ya se está en él, o en modo escritorio, la ventana de apps del launcher (el Inicio de Windows 11).
            if (!(escritorio || enInicio()) || !ventanaApps()) tecla(android.view.KeyEvent.KEYCODE_HOME);
        } else if (p[0].equals("panel") && p[1].matches("qs|noti|recientes|cajon")) {
            // Gestos que el visor detecta (arriba-derecha = ajustes rápidos, arriba-izquierda = notificaciones, tres dedos o
            // subir y mantener = recientes; el cajón ya no tiene tecla): los dibuja el launcher (su receptor exige DUMP: root y shell).
            // Por binder desde este proceso: sin lanzar procesos (instantáneo) y sin pasar descriptores a system_server, que
            // los rechaza de este dominio SELinux ("cmd: Failed transaction": por eso los gestos no abrían nada, 17/11).
            if (!panel(p[1])) sh("cmd activity broadcast -a com.surfacedual.launcher.PANEL -n com.surfacedual.launcher/.OrdenPanel --es cual " + p[1]);
        } else if (p[0].equals("bt") && (p[1].equals("on") || p[1].equals("off"))) {
            // La pila de Bluetooth de Android sigue apagada (sin controlador entra en un bucle de caídas): el estado de
            // Windows solo se guarda para el botón de los ajustes rápidos del launcher ("estado").
            synchronized (cerrojo) { btWindows = p[1]; }
        }
    }

    static int tareaFrente() {
        try {
            for (String t : sh("am stack list").split("\n")) {
                t = t.trim();
                if (!t.startsWith("taskId=") || t.startsWith("taskId=0:") || t.contains("com.surfacedual.launcher/")) continue;
                int i = t.indexOf(':');
                if (i > 7) return Integer.parseInt(t.substring(7, i));
            }
        } catch (Exception e) { Log.w(TAG, "tareaFrente", e); }
        return -1;
    }

    // Android 17 ya no tiene setTaskWindowingMode: relanzar la raíz de la tarea con --windowingMode 5 (como tocar su
    // ícono) pasa la tarea existente a ventana libre sin crear otra actividad. Medido: Ajustes y Edge -> mode=freeform.
    static void flotar() throws Exception {
        for (String t : sh("am stack list").split("\n")) {
            t = t.trim();
            if (!t.startsWith("taskId=") || t.startsWith("taskId=0:") || !t.contains("visible=true") || t.contains("com.surfacedual.launcher/")) continue;
            String[] c = t.split(" ");
            if (c.length < 2 || !c[1].matches("[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+")) continue;
            sh("am start --windowingMode 5 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n " + c[1].replace("$", "\\$"));
            Log.i(TAG, "flotar " + c[1]);
            return;
        }
    }

    static void split() throws Exception {
        int id = tareaFrente();
        if (id <= 0) return;
        // 28/11 (issue #10): con una división activa la tarea ya está en una mitad y moveToSideStage tira SystemUI
        if (sh("dumpsys activity service SystemUIService WMShell").contains("isSplitActive=true")) return;
        sh("dumpsys activity service SystemUIService WMShell splitscreen moveToSideStage " + id + " 0 >/dev/null 2>&1");   // SystemUI escribe a /dev/null: sin permiso sobre /data/local/tmp
        Thread.sleep(150);
        sh("input keyevent 187");
        Log.i(TAG, "split tarea " + id);
    }

    // Modo escritorio (F7/plan/modo_escritorio_diseno.md §13-§14 y §16 "Implementación: Visor y agente"). Entrar = la pantalla 0 en
    // desktop-first (las apps que se abren van a ventana); salir = otra vez fullscreen y sacar de la desk cada tarea (volver a
    // fullscreen no las saca). Nunca moveTaskToDesk: a una desk sin registrar tumba SystemUI (medido 3/12).
    static final String WMSHELL = "dumpsys activity service SystemUIService WMShell";
    // Overlay que se enciende con el modo escritorio y se apaga al salir: sin barra de estado (dueño, 5/12/2026: la hora y la batería ya
    // están en la Barra; RutaA/fase4/overlay/sondas/escritorio). Un overlay persiste al reiniciar: al arrancar se ajusta al modo (main).
    static final String RESERVA = "com.surfacedual.overlay.escritorio";
    static final Object cerrojoEscritorio = new Object();   // entrar/salir (Visor en ORDENES, launcher en colaLauncher) y ventana(): una a la vez
    static volatile boolean escritorio;   // lo último observado en WM, no lo pedido

    // Modo de ventanas de la pantalla 0 por binder (lo mismo que "wm get/set-display-windowing-mode", sin lanzar un proceso: ~ms);
    // si esta build no tuviera los métodos, la orden de shell.
    static Object wms;
    static int modoPantalla() throws Exception {
        try { if (wms == null) wms = servicio("window", "android.view.IWindowManager"); return (Integer) wms.getClass().getMethod("getWindowingMode", int.class).invoke(wms, 0); }
        catch (NoSuchMethodException e) { return sh("wm get-display-windowing-mode -d 0").contains("freeform") ? 5 : 1; }
    }
    static void ponerModoPantalla(int m) throws Exception {
        try { if (wms == null) wms = servicio("window", "android.view.IWindowManager"); wms.getClass().getMethod("setWindowingMode", int.class, int.class).invoke(wms, 0, m); }
        catch (NoSuchMethodException e) { sh("wm set-display-windowing-mode -d 0 " + m); }
    }
    static boolean enEscritorio() throws Exception { return modoPantalla() == 5; }
    // Fallo E1: con enable_freeform_support=1 Android guarda por app el modo y tamaño de su última ventana (LaunchParamsPersister) y lo
    // reaplica aunque la pantalla esté en fullscreen: en tableta, apps en ventana. Se olvida al salir del modo escritorio (en otro hilo:
    // el cambio no espera). El precio: el tamaño de ventana de cada app no sobrevive de una sesión de escritorio a la siguiente.
    static final java.util.concurrent.ExecutorService OLVIDAR = java.util.concurrent.Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "olvidar-ventanas"); t.setDaemon(true); return t; });
    static void olvidarVentanas() {
        int yo = pedidosEscritorio.get();   // si llega otro cambio de modo mientras tanto, no se toca su sesión (revisión Gemini/Nemotron r1)
        OLVIDAR.execute(() -> {
            try {
                java.util.ArrayList<String> ps = new java.util.ArrayList<>();
                for (String l : sh("cmd package list packages", 10).split("\n")) if (l.startsWith("package:")) ps.add(l.substring(8).trim());
                Object atm = atm();
                synchronized (cerrojoEscritorio) {
                    if (escritorio || yo != pedidosEscritorio.get()) { Log.i(TAG, "ventanas: no se olvidan (otro cambio de modo)"); return; }
                    atm.getClass().getMethod("clearLaunchParamsForPackages", java.util.List.class).invoke(atm, ps);
                }
                Log.i(TAG, "ventanas olvidadas: " + ps.size() + " paquetes");
            } catch (Exception e) { Log.w(TAG, "olvidar ventanas: " + e); }
        });
    }

    // Una orden a la vez y solo la última: si llega otra mientras una está en curso, la que espera y ya no es la última no se hace
    // (pulsar 3 veces no encola 3 cambios que se ejecutan tarde). Nunca lanza: quien pide recibe lo observado.
    static final java.util.concurrent.atomic.AtomicInteger pedidosEscritorio = new java.util.concurrent.atomic.AtomicInteger();
    static final java.util.concurrent.ExecutorService AVISO_ESCRITORIO = java.util.concurrent.Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "aviso-escritorio"); t.setDaemon(true); return t; });   // avisos al launcher, en orden (daemon: "--orden" no se queda colgado)
    static int genLinea;   // generación de la línea "escritorio" del Visor que se está aplicando (solo el hilo de ORDENES)
    static void escritorio(boolean on, int yo) {
        synchronized (cerrojoEscritorio) {
            if (yo != pedidosEscritorio.get()) { Log.i(TAG, "escritorio " + (on ? "on" : "off") + ": sustituida por una más nueva"); return; }
            long t0 = android.os.SystemClock.uptimeMillis(); int n = 0;
            try {
                ponerModoPantalla(on ? 5 : 1);
                if (on != escritorio) minimizadas.clear();   // las de un Win+D de antes no vuelven en otra sesión del modo (repetir "on" las conserva)
                if (!on) {
                    StringBuilder ids = new StringBuilder();
                    for (Object t : vivas()) if (enDesk(t)) { ids.append(' ').append(t.getClass().getField("taskId").getInt(t)); n++; }
                    // Todas a la vez (un dumpsys por tarea, en paralelo; cada una por su lado: una que falle no deja a las demás dentro). Solo enteros de getTasks.
                    // timeout 4 en cada hijo: al vencer, ninguno sigue sacando tareas tras la respuesta (sh() solo mata al sh padre).
                    if (n > 0) sh("for i in" + ids + "; do timeout 4 " + WMSHELL + " desktopmode moveTaskOutOfDesk $i >/dev/null 2>&1 & done; wait", 5);
                    int quedan = 0; for (Object t : vivas()) if (enDesk(t)) quedan++;
                    if (quedan > 0) Log.w(TAG, "escritorio off: " + quedan + " tareas siguen en la desk");   // el modo ya es fullscreen: las apps nuevas abren a pantalla completa
                    olvidarVentanas();
                }
            } catch (Exception e) { Log.w(TAG, "escritorio " + (on ? "on" : "off") + ": " + e); }
            finally {
                reconciliar();   // la reserva sigue al modo real, también si la limpieza falló (Codex r4)
                anunciarEscritorio(true);   // también si algo falló: Visor y launcher muestran lo que hay, no lo pedido
            }
            Log.i(TAG, "escritorio " + (on ? "on" : "off") + ": " + (android.os.SystemClock.uptimeMillis() - t0) + " ms, " + n + " tareas sacadas");
        }
    }
    static void anunciarEscritorio(boolean barra) {   // tras reconciliar() (si no leyó, lo último visto); barra = despertar su hilo (nunca desde él: bucle)
        boolean e = escritorio;
        synchronized (cerrojo) { encolar("escritorio", e ? "1" : "0"); }
        // Barra y botón de ajustes rápidos: todos los avisos (binder y su respaldo por shell) en un solo hilo que lee el estado al enviar y repite
        // si cambió mientras tanto; el último que llega al launcher es siempre el estado actual (un "on" lento no pisa un "off" posterior).
        AVISO_ESCRITORIO.execute(() -> {
            for (String v = null; ; ) {
                String ahora = escritorio ? "on" : "off";
                if (ahora.equals(v)) return;
                v = ahora;
                if (!alLauncher("escritorio", v))
                    try { sh("cmd activity broadcast --receiver-foreground -a com.surfacedual.launcher.PANEL -n com.surfacedual.launcher/.OrdenPanel --es escritorio " + v); }
                    catch (Exception x) { Log.w(TAG, "escritorio: al launcher: " + x); }
            }
        });
        if (e) { if (barra) avisarBarra(); }   // la Barra recién puesta recibe las abiertas
        else soltarRaton();   // sin modo escritorio no hay hover: el "fuera" del Visor llegaría solo con el siguiente movimiento
        Log.i(TAG, "escritorio " + (e ? "on" : "off"));
    }

    // Tareas vivas de arriba abajo, todas las pantallas (getTasks cambia de firma entre versiones: se rellena por tipos; -1 = cualquier pantalla).
    static java.util.List<?> vivas() throws Exception {
        Object atm = atm();
        for (java.lang.reflect.Method m : atm.getClass().getMethods()) {
            if (!m.getName().equals("getTasks")) continue;
            Class<?>[] t = m.getParameterTypes(); Object[] v = new Object[t.length];
            for (int k = 0; k < t.length; k++) v[k] = t[k] == int.class ? (Object) (k == 0 ? 50 : -1) : t[k] == boolean.class ? (Object) false : null;
            return (java.util.List<?>) m.invoke(atm, v);
        }
        throw new NoSuchMethodException("getTasks");
    }
    static Object configVentana(Object t) throws Exception {
        Object c = t.getClass().getField("configuration").get(t);
        return c.getClass().getField("windowConfiguration").get(c);
    }
    // Ventana de la desk: en ventana libre y colgando de una raíz (la desk o su raíz de minimizadas). Las de "flotar" no tienen raíz.
    static boolean enDesk(Object t) throws Exception { return entero(configVentana(t), "getWindowingMode") == 5 && t.getClass().getField("parentTaskId").getInt(t) > 0; }
    static boolean maximizada(Object t) throws Exception {
        Object w = configVentana(t);
        android.graphics.Rect b = (android.graphics.Rect) w.getClass().getMethod("getBounds").invoke(w), m = (android.graphics.Rect) w.getClass().getMethod("getMaxBounds").invoke(w);
        return b.width() >= m.width() && b.bottom == m.bottom;   // Meta+= deja (0,48)-(2880,1920) (medido 3/12); una app abierta a (0,48)-(2880,1968) no lo está
    }
    // Win+flechas como Windows (Codex): la tecla de AOSP según el estado de la ventana. 0 = nada.
    static int teclaVentana(String v, boolean maximizada) {
        switch (v) {
            case "izq": return android.view.KeyEvent.KEYCODE_LEFT_BRACKET;
            case "der": return android.view.KeyEvent.KEYCODE_RIGHT_BRACKET;
            case "max": return maximizada ? 0 : android.view.KeyEvent.KEYCODE_EQUALS;   // Meta+= alterna: ya maximizada, nada
            case "abajo": return maximizada ? android.view.KeyEvent.KEYCODE_EQUALS : android.view.KeyEvent.KEYCODE_MINUS;   // restaurar; si no, minimizar
            default: return 0;
        }
    }
    // shortcut: en memoria; si el agente se reinicia, un Win+D posterior no sube las bajadas antes (siguen en la Barra). Guardarla si molesta.
    static final java.util.ArrayList<Integer> minimizadas = new java.util.ArrayList<>();   // las que bajó "ventana escritorio", de arriba abajo (con cerrojoEscritorio)
    // Órdenes del Visor en modo escritorio: izq|der|max|abajo (Win+flechas), cerrar (Alt+F4, como la X: removeTask), escritorio
    // (Win+D, tres dedos abajo: minimizar todas; otra vez, volver a subirlas, como Windows) y disenos (Win+Z).
    static void ventana(String v) throws Exception { synchronized (cerrojoEscritorio) {
        if (!escritorio) return;   // un "off" del launcher pudo ganar la carrera: fuera del modo, nada
        java.util.ArrayList<Object> visibles = new java.util.ArrayList<>(); java.util.HashSet<Integer> bajadas = new java.util.HashSet<>(); Object f = null;
        for (Object t : vivas()) if (enDesk(t)) {
            if (!t.getClass().getField("isVisible").getBoolean(t)) { bajadas.add(t.getClass().getField("taskId").getInt(t)); continue; }
            visibles.add(t);
            if (f == null && t.getClass().getField("isFocused").getBoolean(t)) f = t;
        }
        if (v.equals("escritorio")) {
            Object atm = atm(); java.lang.reflect.Method traer = atm.getClass().getMethod("startActivityFromRecents", int.class, android.os.Bundle.class);
            if (visibles.isEmpty()) {   // de abajo arriba: la que estaba enfocada vuelve la última, encima y con el foco
                int g = pedidosEscritorio.get();
                for (int i = minimizadas.size() - 1; i >= 0 && g == pedidosEscritorio.get(); i--) if (bajadas.contains(minimizadas.get(i)))   // solo las que siguen bajadas en la desk; un cambio de modo corta
                    try { traer.invoke(atm, minimizadas.get(i), null); } catch (Exception e) { Log.w(TAG, "ventana escritorio: " + minimizadas.get(i) + ": " + e); }
                minimizadas.clear(); return;
            }
            int g = pedidosEscritorio.get();
            for (Object t : visibles) {
                if (g != pedidosEscritorio.get()) break;   // llegó entrar/salir del modo: suelta el cerrojo ya
                int id = t.getClass().getField("taskId").getInt(t); if (bajar(id, t == f) && !minimizadas.contains(id)) minimizadas.add(id); f = null;
            }   // sin vaciar: las de un Win+D anterior también vuelven
            return;
        }
        if (f == null) return;   // el foco no está en una ventana (el inicio, la Barra): nada, como Windows en el escritorio
        if (v.equals("disenos")) { alLauncher("snap", "mostrar," + f.getClass().getField("taskId").getInt(f) + ",clic"); return; }   // Win+Z: panel de diseños tocable (§6.4)
        if (v.equals("cerrar")) { int id = f.getClass().getField("taskId").getInt(f); android.app.TaskInfo ti = (android.app.TaskInfo) f; android.content.ComponentName cn = ti.baseIntent != null && ti.baseIntent.getComponent() != null ? ti.baseIntent.getComponent() : ti.baseActivity; String pkg = cn == null ? null : cn.getPackageName();
            if (pkg == null || pkg.equals("com.surfacedual.launcher") || pkg.equals("com.android.systemui")) return;   // nunca el inicio ni SystemUI (ya no están en la desk: por si acaso)
            atm().getClass().getMethod("removeTask", int.class).invoke(atm(), id); Log.i(TAG, "ventana cerrar " + id); return; }
        int k = teclaVentana(v, maximizada(f));
        if (k != 0) combinacion(k);
    } }
    // Una ventana de la desk a la zona elegida en el panel de diseños: resizeTask como el usuario al arrastrar un borde (sin relanzar la app).
    // Solo una tarea en ventana libre de la desk y un rectángulo dentro de su pantalla de 320x240 px como mínimo. Nunca moveTaskToDesk.
    static boolean colocar(int id, android.graphics.Rect r) throws Exception { synchronized (cerrojoEscritorio) {
        if (!escritorio) return false;   // llegó tarde, tras salir del modo
        for (Object t : vivas()) if (t.getClass().getField("taskId").getInt(t) == id) {
            Object w = configVentana(t);
            if (!enDesk(t) || !((android.graphics.Rect) w.getClass().getMethod("getMaxBounds").invoke(w)).contains(r) || r.width() < 320 || r.height() < 240) return false;
            atm().getClass().getMethod("resizeTask", int.class, android.graphics.Rect.class, int.class).invoke(atm(), id, r, 1 /* RESIZE_MODE_USER */);   // void en la 17 (medido)
            Log.i(TAG, "colocar " + id + " " + r.toShortString());
            return true;
        }
        return false;
    } }
    // Minimizar una ventana de la desk (Barra: clic en la enfocada). Meta+- solo baja la enfocada: si no lo está, se trae antes al frente.
    static boolean minimizar(int id) throws Exception { synchronized (cerrojoEscritorio) {
        if (!escritorio) return false;
        for (Object t : vivas()) if (t.getClass().getField("taskId").getInt(t) == id)
            return enDesk(t) && t.getClass().getField("isVisible").getBoolean(t) && bajar(id, t.getClass().getField("isFocused").getBoolean(t));
        return false;
    } }
    static boolean bajar(int id, boolean enfocada) throws Exception {
        if (!enfocada) {
            Object atm = atm(); atm.getClass().getMethod("startActivityFromRecents", int.class, android.os.Bundle.class).invoke(atm, id, null);
            if (!esperar(id, true)) { Log.w(TAG, "minimizar " + id + ": sin foco, se deja"); return false; }   // Meta+- bajaría otra
        }
        combinacion(android.view.KeyEvent.KEYCODE_MINUS);
        return esperar(id, false);
    }
    // Hasta 500 ms a que la tarea quede enfocada (foco) o deje de verse (!foco). Las transiciones de WMShell son asíncronas.
    static boolean esperar(int id, boolean foco) throws Exception {
        for (int i = 0; i < 10; i++) {
            Thread.sleep(50);
            boolean vista = false;
            for (Object t : vivas()) if (t.getClass().getField("taskId").getInt(t) == id)
                vista = t.getClass().getField(foco ? "isFocused" : "isVisible").getBoolean(t);
            if (vista == foco) return true;
        }
        return false;
    }
    /** Meta+tecla inyectada como "input keycombination META_LEFT <tecla>" (medido 3/12: AOSP ajusta, maximiza y minimiza con ellas). */
    static void combinacion(int codigo) throws Exception {
        long t = android.os.SystemClock.uptimeMillis();
        int meta = android.view.KeyEvent.META_META_ON | android.view.KeyEvent.META_META_LEFT_ON;
        int[][] pasos = { { android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_META_LEFT, meta }, { android.view.KeyEvent.ACTION_DOWN, codigo, meta },
                { android.view.KeyEvent.ACTION_UP, codigo, meta }, { android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_META_LEFT, 0 } };
        for (int[] p : pasos)
            inyectar(new android.view.KeyEvent(t, android.os.SystemClock.uptimeMillis(), p[0], p[1], 0, p[2], android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
                    android.view.KeyEvent.FLAG_FROM_SYSTEM, android.view.InputDevice.SOURCE_KEYBOARD));
    }
    static void autopruebaEscritorio() {
        int L = android.view.KeyEvent.KEYCODE_LEFT_BRACKET, R = android.view.KeyEvent.KEYCODE_RIGHT_BRACKET, E = android.view.KeyEvent.KEYCODE_EQUALS, M = android.view.KeyEvent.KEYCODE_MINUS;
        boolean ok = teclaVentana("izq", false) == L && teclaVentana("izq", true) == L && teclaVentana("der", true) == R
                && teclaVentana("max", false) == E && teclaVentana("max", true) == 0 && teclaVentana("abajo", true) == E && teclaVentana("abajo", false) == M
                && teclaVentana("cerrar", false) == 0 && teclaVentana("otra", false) == 0
                && RATON.matcher("raton der,1,2,1;sobre,3,4;fuera;izq,5,6,2;der,7,8,0").matches() && RATON.matcher("raton fuera" + ";fuera".repeat(31)).matches()
                && !RATON.matcher("raton fuera" + ";fuera".repeat(32)).matches() && ("raton der,99999,99999,1" + ";der,99999,99999,1".repeat(31)).length() <= TOPE_RATON && !RATON.matcher("raton der,1,2,2").matches() && !RATON.matcher("raton sobre,-1,2").matches() && !RATON.matcher("raton izq,1,2").matches();
        System.out.println(ok ? "escritorio OK" : "escritorio FALLA");
        if (!ok) System.exit(1);
    }

    // Volumen: el altavoz pasa a "volumen absoluto" (como un BT o un HDMI-CEC): la barra de Android solo informa a quien
    // maneja el volumen, aquí Windows. Si el agente muere, AudioService lo detecta y el altavoz vuelve al volumen normal.
    static void volumenAbsoluto(int v) throws Exception {
        Context ctx = new ContextWrapper(null) {
            @Override public Context getApplicationContext() { return this; }
            @Override public String getOpPackageName() { return "com.android.shell"; }
            @Override public String getPackageName() { return "com.android.shell"; }
        };
        Class<?> c = Class.forName("android.media.AudioDeviceVolumeManager");
        Object m = c.getConstructor(Context.class).newInstance(ctx);
        Class<?> ada = Class.forName("android.media.AudioDeviceAttributes");
        Object alt = ada.getConstructor(int.class, int.class, String.class).newInstance(2 /* ROLE_OUTPUT */, 2 /* TYPE_BUILTIN_SPEAKER */, "");
        Class<?> oyente = Class.forName("android.media.AudioDeviceVolumeManager$OnAudioDeviceVolumeChangedListener");
        Object o = Proxy.newProxyInstance(Agente.class.getClassLoader(), new Class<?>[] { oyente }, (px, mt, args) -> {
            if (mt.getName().equals("onAudioDeviceVolumeChanged")) volumenCambio(args[1]);
            return mt.getName().equals("hashCode") ? 0 : mt.getName().equals("equals") ? px == args[0] : null;
        });
        c.getMethod("setDeviceAbsoluteVolumeBehavior", ada, info().getClass(), Executor.class, oyente).invoke(m, alt, info(v), directo, o);
        altavoz = alt; adm = m;
        Log.i(TAG, "altavoz en volumen absoluto, Windows " + v);
    }

    static Object info() throws Exception { return info(0); }
    static Object info(int v) throws Exception {   // VolumeInfo de la música en la escala de Windows (0-100)
        Class<?> b = Class.forName("android.media.VolumeInfo$Builder");
        Object x = b.getConstructor(int.class).newInstance(3 /* STREAM_MUSIC */);
        x = b.getMethod("setMinVolumeIndex", int.class).invoke(x, 0);
        x = b.getMethod("setMaxVolumeIndex", int.class).invoke(x, 100);
        x = b.getMethod("setVolumeIndex", int.class).invoke(x, v);
        return b.getMethod("build").invoke(x);
    }

    // Android -> Windows. Los avisos solo encolan: nunca escriben en el socket desde un hilo binder.
    static void volumenCambio(Object vi) throws Exception {
        int v = (int) vi.getClass().getMethod("getVolumeIndex").invoke(vi);
        synchronized (cerrojo) {
            if (v == volWindows) return;   // notifyAbsoluteVolumeChanged no avisa de vuelta (medido): esto solo evita repetir
            volWindows = v;
            encolar("vol", "" + v);
        }
    }

    // Brillo actual (también el temporal mientras se arrastra la barra) como posición de la barra de Android (0-100),
    // que es lo que se muestra igual en Windows. Misma cuenta que SystemUI: normalizar entre mínimo y máximo y pasar a gamma.
    static void brilloCambio() {
        try {
            Object bi = dm.getClass().getMethod("getBrightnessInfo", int.class).invoke(dm, 0);
            Class<?> c = bi.getClass();
            float lin = c.getField("brightness").getFloat(bi), min = c.getField("brightnessMinimum").getFloat(bi), max = c.getField("brightnessMaximum").getFloat(bi);
            float g = (float) Class.forName("com.android.internal.display.BrightnessUtils").getMethod("convertLinearToGamma", float.class).invoke(null, (lin - min) / (max - min));
            int p = Math.round(g * 100);
            synchronized (cerrojo) {
                if (Math.abs(p - briWindows) <= 1) return;   // histéresis: el redondeo gamma/lineal no rebota hacia Windows
                briWindows = p;
                encolar("bri", "" + p);
            }
        } catch (Exception e) { Log.w(TAG, "brillo", e); }
    }

    // El Wi-Fi cambió: se pregunta a WifiService quién llamó por última vez a setWifiEnabled (respuesta asíncrona).
    static void wifiCambio() {
        Socket s;
        synchronized (cerrojo) { s = sesion; }
        if (s == null || wifiEstado() == null) return;   // sin Visor, o a medio cambiar
        try {
            Class<?> il = Class.forName("android.net.wifi.ILastCallerListener");
            wifi.getClass().getMethod("getLastCallerInfoForApi", int.class, il).invoke(wifi, 2 /* API_WIFI_ENABLED */,
                oyente(il.getName(), d -> wifiLlamador(s, d.readString(), d.readInt() != 0)));   // onResult(paquete, encender)
        } catch (Exception e) { Log.w(TAG, "wifi", e); }
    }

    // Apagar el Wi-Fi de Windows corta su red: solo lo mueve un gesto del usuario en Android (Ajustes o configuración
    // rápida). No cuentan lo que pidieron el agente o whpx_init (cmd wifi = com.android.shell), los fallos ni el modo avión
    // (no pasan por setWifiEnabled), ni un estado distinto de lo pedido, ni una respuesta de otra sesión. Ante la duda, nada.
    static void wifiLlamador(Socket deSesion, String paquete, boolean encender) {
        String e = wifiEstado();
        Log.i(TAG, "wifi " + e + ", último llamador " + paquete + " " + encender);
        synchronized (cerrojo) {
            if (deSesion != sesion || e == null || paquete == null || paquete.equals("com.android.shell") || !e.equals(encender ? "on" : "off") || e.equals(wifiWindows)) return;
            wifiWindows = e;
            encolar("wifi", e);
        }
    }

    static String wifiEstado() {
        try {
            int s = (int) wifi.getClass().getMethod("getWifiEnabledState").invoke(wifi);
            return s == 3 ? "on" : s == 1 ? "off" : null;   // WIFI_STATE_ENABLED / DISABLED
        } catch (Exception e) { return null; }
    }

    // Alguna app pide el GPS (por la ubicación combinada de Play o directo): se avisa a Windows para que encienda la suya
    // solo entonces. Solo "gps": la combinada deja pedidos BALANCED de intervalo enorme siempre activos (dumpsys 17/11).
    static void oirUbicacion() throws Exception {
        Object lm = servicio("location", "android.location.ILocationManager");
        Class<?> il = Class.forName("android.location.provider.IProviderRequestListener"), pr = Class.forName("android.location.provider.ProviderRequest");
        android.os.Parcelable.Creator<?> crear = (android.os.Parcelable.Creator<?>) pr.getField("CREATOR").get(null);
        java.lang.reflect.Method activo = pr.getMethod("isActive");
        lm.getClass().getMethod("addProviderRequestListener", il).invoke(lm, oyente(il.getName(), d -> {   // onProviderRequestChanged(proveedor, pedido)
            if (!"gps".equals(d.readString())) return;
            try {
                boolean on = d.readInt() != 0 && (boolean) activo.invoke(crear.createFromParcel(d));   // pedido nulo: apagado
                synchronized (cerrojo) { if (on == gpsAndroid) return; gpsAndroid = on; encolar("gps", on ? "on" : "off"); }
                if (!on) alAyudante("sinloc");   // nadie pide ubicación: fuera el proveedor de prueba
                Log.i(TAG, "gps pedido " + on);
            } catch (Exception e) { Log.w(TAG, "gps", e); }
        }));
    }

    // Ayudante con uid shell (portapapeles y ubicación simulada): lo arranca el agente y le habla por su entrada estándar.
    // Si muere, renace con la próxima línea de Windows o tras una espera que se duplica (sin bucle de arranques).
    static final Object cerrojoAyudante = new Object();
    static Process ayudante;
    static long esperaAyudante = 5000;

    static void alAyudante(String linea) {
        synchronized (cerrojoAyudante) {
            try {
                if (ayudante == null || !ayudante.isAlive()) {
                    Process p = new ProcessBuilder("/system/bin/app_process", "/", "Agente", "--ayudante").redirectError(ProcessBuilder.Redirect.INHERIT).start();
                    ayudante = p;
                    Thread t = new Thread(() -> leerAyudante(p));
                    t.setDaemon(true);
                    t.start();
                }
                if (linea != null) { ayudante.getOutputStream().write((linea + "\n").getBytes(StandardCharsets.UTF_8)); ayudante.getOutputStream().flush(); }
            } catch (IOException e) { Log.w(TAG, "ayudante", e); if (ayudante != null) ayudante.destroy(); ayudante = null; }
        }
    }

    static void leerAyudante(Process p) {
        long inicio = System.currentTimeMillis();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            for (String l; (l = r.readLine()) != null; ) {
                String[] m = l.startsWith("mini ") ? l.split(" ") : null;   // respuesta a miniatura(): "mini id hora jpeg|=|-"
                if (m != null && m.length == 4) { java.util.concurrent.CompletableFuture<String[]> f = minis.get(Integer.parseInt(m[1])); if (f != null) f.complete(m); continue; }
                if (l.matches("clip(img|files) [0-9a-f]{12}")) { synchronized (cerrojo) { encolar(l.substring(0, l.indexOf(' ')), l.substring(l.indexOf(' ') + 1)); } continue; }
                if (!l.startsWith("clip ") || l.length() > TOPE_CLIP + 5) continue;
                String v = l.substring(5);
                synchronized (cerrojo) { if (v.equals(clipWindows)) continue; clipWindows = v; encolar("clip", v); }
            }
        } catch (IOException e) { }
        Log.w(TAG, "ayudante terminó");
        try {
            synchronized (cerrojoAyudante) { esperaAyudante = System.currentTimeMillis() - inicio > 600000 ? 5000 : Math.min(esperaAyudante * 2, 600000); }
            Thread.sleep(esperaAyudante);
            synchronized (cerrojoAyudante) { if (ayudante == p || ayudante == null) alAyudante(null); }   // si otro ya lo relanzó, nada
        } catch (InterruptedException e) { }
    }

    // --ayudante: pasa a uid shell (com.android.shell tiene READ_CLIPBOARD_IN_BACKGROUND, como scrcpy). Entrada "clip <b64>"
    // y "loc lat,lon,precisión"; salida "clip <b64>" cuando se copia algo en Android. Sin ecos: recuerda el último texto.
    static String clipVisto;
    static void ayudante() throws Exception {
        if (android.system.Os.getuid() == 0) { android.system.Os.setgid(2000); android.system.Os.setuid(2000); }
        // Sin privilegios de root: uid/gid shell y ningún grupo 0 heredado (Os no expone setgroups; el servicio de init
        // del agente no declara grupos extra). Si no se cumple, no arranca.
        String estado = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("/proc/self/status")), StandardCharsets.US_ASCII);
        if (!estado.matches("(?s).*\nUid:\t2000\t2000\t2000\t2000\n.*") || !estado.matches("(?s).*\nGid:\t2000\t2000\t2000\t2000\n.*")
                || java.util.Arrays.asList(estado.replaceFirst("(?s).*\nGroups:([^\n]*)\n.*", "$1").trim().split("\\s+")).contains("0"))
            throw new SecurityException("ayudante con privilegios");
        Object cb = servicio("clipboard", "android.content.IClipboard");
        java.lang.reflect.Method leer = cb.getClass().getMethod("getPrimaryClip", String.class, String.class, int.class, int.class);
        java.lang.reflect.Method poner = cb.getClass().getMethod("setPrimaryClip", android.content.ClipData.class, String.class, String.class, int.class, int.class);
        Class<?> io = Class.forName("android.content.IOnPrimaryClipChangedListener");
        cb.getClass().getMethod("addPrimaryClipChangedListener", io, String.class, String.class, int.class, int.class).invoke(cb, oyente(io.getName(), d -> {
            try {
                android.content.ClipData x = (android.content.ClipData) leer.invoke(cb, SHELL, null, 0, 0);
                CharSequence c = x == null || x.getItemCount() == 0 ? null : x.getItemAt(0).getText();
                android.os.PersistableBundle ex = x == null ? null : x.getDescription().getExtras();
                if (ex != null && ex.getBoolean("sd.remoto")) { generacion.incrementAndGet(); synchronized (Agente.class) { clipVisto = c == null ? null : c.toString(); } return; }   // lo publico Windows (via launcher): ni eco ni orden de llegada importan
                if (c == null || c.length() == 0) { if (x != null && x.getItemCount() > 0) { final int g = generacion.incrementAndGet(); COPIAS.execute(() -> aWindows(x, g)); } return; }   // sin texto: imagen o archivos
                generacion.incrementAndGet();
                String t = c.toString(), b = java.util.Base64.getEncoder().encodeToString(t.getBytes(StandardCharsets.UTF_8));
                synchronized (Agente.class) {
                    if (t.equals(clipVisto) || b.length() > TOPE_CLIP) return;
                    clipVisto = t;
                    System.out.println("clip " + b);
                    System.out.flush();
                }
            } catch (Exception e) { Log.w(TAG, "clip", e); }
        }), SHELL, null, 0, 0);
        boolean simulando = false;
        BufferedReader r = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        for (String l; (l = r.readLine()) != null; ) {
            try {
                if (l.startsWith("clip ")) {
                    String t = new String(java.util.Base64.getDecoder().decode(l.substring(5)), StandardCharsets.UTF_8);
                    generacion.incrementAndGet();
                    synchronized (Agente.class) { clipVisto = t; }
                    // Texto e imagen/archivos salen por el mismo camino (el launcher, en orden de llegada): si no, un clip de archivos retrasado pisaria al texto nuevo.
                    if (alLauncher("cliptxt", l.substring(5))) continue;
                    android.content.ClipData x = android.content.ClipData.newPlainText("Windows", t);
                    // Copia remota: sin la burbuja "copiado" de SystemUI (la respeta con ro.boot.qemu=1, medido 17/11)
                    android.os.PersistableBundle extra = new android.os.PersistableBundle();
                    extra.putBoolean("com.android.systemui.SUPPRESS_CLIPBOARD_OVERLAY", true);
                    extra.putBoolean("sd.remoto", true);
                    x.getDescription().setExtras(extra);
                    poner.invoke(cb, x, SHELL, null, 0, 0);
                } else if (l.matches("clip(img|files) [0-9a-f]{12}")) {
                    generacion.incrementAndGet();
                    synchronized (Agente.class) { clipVisto = null; }   // el mismo texto copiado despues en Android debe poder enviarse
                    String id = l.substring(l.indexOf(' ') + 1);
                    deWindows(l.startsWith("clipimg"), id);
                    // El launcher (dueño del proveedor, no exportado) pone el clip y concede la lectura por URI; el uid shell no puede.
                    if (!alLauncher("clip", (l.startsWith("clipimg") ? "img " : "files ") + id)) throw new IOException("launcher no acepta el clip");
                } else if (l.startsWith("loc ")) {
                    int coma = l.lastIndexOf(',');
                    if (!simulando) {   // el proveedor de prueba sustituye al GPS (la VM no tiene) mientras alguien lo pide
                        sh("appops set " + SHELL + " android:mock_location allow; cmd location providers remove-test-provider gps; cmd location providers add-test-provider gps --supportsAltitude --supportsSpeed --supportsBearing; cmd location providers set-test-provider-enabled gps true");
                        simulando = true;
                    }
                    sh("cmd location providers set-test-provider-location gps --location " + l.substring(4, coma) + " --accuracy " + l.substring(coma + 1));
                } else if (l.matches("mini [0-9]{1,9} [0-9]{1,19}")) {
                    String[] m = l.split(" "), res;
                    try { res = capturar(Integer.parseInt(m[1]), Long.parseLong(m[2])).split(" "); } catch (Exception e) { Log.w(TAG, "miniatura " + m[1] + ": " + e); res = new String[] { "0", "-" }; }
                    synchronized (Agente.class) { System.out.println("mini " + m[1] + " " + res[0] + " " + res[1]); System.out.flush(); }
                } else if (l.equals("sinloc")) {   // nadie la pide o se cerró la sesión: el GPS vuelve a ser el de Android
                    sh("cmd location providers remove-test-provider gps; appops set " + SHELL + " android:mock_location default");
                    simulando = false;
                }
            } catch (Exception e) { Log.w(TAG, "ayudante " + l.substring(0, Math.max(0, l.indexOf(' '))), e); }   // sin datos en el registro
        }
    }

    // ---- Portapapeles de imágenes y archivos (diseño: F7/plan/integracion_implementacion.md §2). Corre en el ayudante (uid shell).
    // Windows deja los archivos en Intercambio (9P, RAIZ_INTERC); aquí se copian a /sdcard/.SurfaceDual/<id> (local, legible por el
    // launcher) y el clip lleva URIs de su ContentProvider (Intercambio.java). Lo de Android va al revés: "content read" (shell
    // tiene la concesión que da getPrimaryClip) escribe en Intercambio. Todo con topes y sin pasar nombres por una shell.
    static final String RAIZ_INTERC = "/mnt/vendor/windows/Intercambio", LOCAL_INTERC = "/sdcard/.SurfaceDual",
            AUT_INTERC = "content://com.surfacedual.launcher.intercambio/";
    // Un solo trabajador y cola corta: copiar muchas veces seguidas no apila hilos ni disco.
    static final java.util.concurrent.ExecutorService COPIAS = new java.util.concurrent.ThreadPoolExecutor(1, 1, 0, java.util.concurrent.TimeUnit.MILLISECONDS,
            new java.util.concurrent.ArrayBlockingQueue<>(2), new java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy());
    static final java.util.concurrent.atomic.AtomicInteger generacion = new java.util.concurrent.atomic.AtomicInteger();   // sube con cada clip nuevo en cualquier sentido: una copia lenta de imagen no pisa a un texto posterior
    static final long TOPE_IMAGEN = 20L << 20, TOPE_ARCHIVOS = 50L << 20;
    static final int MAX_ARCHIVOS = 20;

    static boolean nombreOk(String n) {
        return n != null && !n.isEmpty() && n.length() <= 200 && n.indexOf('/') < 0 && n.indexOf('\\') < 0 && n.indexOf(':') < 0 && n.indexOf('\0') < 0
                && !n.equals(".") && !n.equals("..") && !n.endsWith(".") && !n.endsWith(" ");
    }

    static void deWindows(boolean imagen, String id) throws Exception {
        java.io.File orig = new java.io.File(RAIZ_INTERC, id), dest = new java.io.File(LOCAL_INTERC, id);
        java.io.File[] fs = imagen ? new java.io.File[] { new java.io.File(orig, "clip.png") } : orig.listFiles();
        if (fs == null) throw new IOException("sin archivos");
        if (fs.length > MAX_ARCHIVOS) throw new IOException("demasiados archivos");   // el conjunto entero o nada
        java.util.Arrays.sort(fs);
        java.io.File[] viejos = dest.getParentFile().listFiles();   // en /sdcard solo quedan los 3 clips mas nuevos (la limpieza del launcher es solo al arrancar)
        if (viejos != null && viejos.length > 3) {
            java.util.Arrays.sort(viejos, (u, v) -> Long.compare(v.lastModified(), u.lastModified()));
            for (int i = 3; i < viejos.length; i++) { if (new java.io.File(viejos[i], "trabajo.pdf").exists()) continue; java.io.File[] c = viejos[i].listFiles(); if (c != null) for (java.io.File f : c) f.delete(); viejos[i].delete(); }   // los trabajos de impresion en curso no son clips
        }
        dest.mkdirs();
        int n = 0;
        long total = 0;
        for (java.io.File f : fs) {
            if (!f.isFile() || java.nio.file.Files.isSymbolicLink(f.toPath()) || !nombreOk(f.getName())) continue;
            total += f.length();
            if (n >= MAX_ARCHIVOS || total > (imagen ? TOPE_IMAGEN : TOPE_ARCHIVOS)) throw new IOException("demasiado grande");
            copiar(f, new java.io.File(dest, f.getName()), imagen ? TOPE_IMAGEN : TOPE_ARCHIVOS);
            n++;
        }
        if (n == 0) throw new IOException("vacío");
    }

    // Copia contando los bytes que de verdad pasan; si se pasa del tope borra el destino y falla.
    static void copiar(java.io.File o, java.io.File d, long max) throws IOException {
        long n = 0;
        try (java.io.InputStream in = new java.io.FileInputStream(o); java.io.OutputStream out = new java.io.FileOutputStream(d)) {
            byte[] b = new byte[65536];
            for (int k; (k = in.read(b)) > 0; ) { n += k; if (n > max) throw new IOException("demasiado grande"); out.write(b, 0, k); }
        } catch (IOException e) { d.delete(); throw e; }
    }

    static String idNuevo() {
        byte[] b = new byte[6]; new java.security.SecureRandom().nextBytes(b);
        StringBuilder r = new StringBuilder(); for (byte x : b) r.append(String.format("%02x", x)); return r.toString();
    }

    // Una URI de contenido -> archivo en dir. Devuelve false si no es content:// o se pasa de tamaño.
    // Cuenta los bytes mientras copia: una URI hostil que no acaba no llena el disco (se corta al pasar el tope o a los 30 s).
    static void vigilar(Process p, int segundos) {   // plazo externo: un "content" que se cuelga sin dar bytes se termina y sus flujos devuelven -1
        Thread t = new Thread(() -> { try { if (!p.waitFor(segundos, java.util.concurrent.TimeUnit.SECONDS)) p.destroyForcibly(); } catch (InterruptedException e) { p.destroyForcibly(); } });
        t.setDaemon(true); t.start();
    }

    static boolean traer(android.net.Uri u, java.io.File dest, long maximo) throws Exception {
        Process p = new ProcessBuilder("/system/bin/content", "read", "--uri", u.toString()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        vigilar(p, 30);
        long fin = System.currentTimeMillis() + 30000, n = 0; boolean bien = true;
        try (java.io.InputStream in = p.getInputStream(); java.io.OutputStream out = new java.io.FileOutputStream(dest)) {
            byte[] b = new byte[65536];
            for (int k; (k = in.read(b)) > 0; ) {
                n += k;
                if (n > maximo || System.currentTimeMillis() > fin) { bien = false; break; }
                out.write(b, 0, k);
            }
        } finally { if (!bien) p.destroyForcibly(); }
        bien = bien && p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0;   // si lo mato el plazo no sale 0: no se acepta un archivo cortado
        if (!bien) dest.delete();
        return bien && n > 0;
    }

    static String nombreDe(android.net.Uri u, int i) {
        Process p = null;
        try {
            p = new ProcessBuilder("/system/bin/content", "query", "--uri", u.toString(), "--projection", "_display_name").redirectError(ProcessBuilder.Redirect.DISCARD).start();
            vigilar(p, 10);
            byte[] b = new byte[4096]; int n = 0, k;   // solo el principio de la salida: una URI hostil no llena la memoria
            try (java.io.InputStream in = p.getInputStream()) { while (n < b.length && (k = in.read(b, n, b.length - n)) > 0) n += k; }
            String o = new String(b, 0, n, StandardCharsets.UTF_8);
            int q = o.indexOf("_display_name=");
            if (q >= 0) { String s = o.substring(q + 14).split("\n")[0].trim().replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_"); if (nombreOk(s)) return s; }
        } catch (Exception e) { }
        finally { if (p != null) p.destroyForcibly(); }
        return "archivo" + i;
    }

    // Copia lo que Android acaba de copiar (imagen o archivos) a Intercambio y avisa a Windows con el id. Ignora lo que puso Windows.
    static void aWindows(android.content.ClipData x, int g) {
        String id = idNuevo(); java.io.File d = new java.io.File(RAIZ_INTERC, id);
        try {
            boolean imagen = x.getItemCount() == 1 && x.getDescription().hasMimeType("image/*");   // varias fotos o una mezcla viajan como archivos
            if (x.getItemCount() > MAX_ARCHIVOS) return;   // el conjunto entero o nada
            long total = 0; int n = 0;
            for (int i = 0; i < x.getItemCount() && n < MAX_ARCHIVOS; i++) {
                android.net.Uri u = x.getItemAt(i).getUri();
                if (u == null || !"content".equals(u.getScheme())) continue;
                if (u.toString().startsWith(AUT_INTERC)) return;   // eco de lo que puso Windows
                d.mkdirs();
                String nm = imagen ? "clip.png" : nombreDe(u, i); java.io.File f = new java.io.File(d, nm);
                for (int k = n; f.exists(); k++) f = new java.io.File(d, k + "_" + nm);   // repetido: prefijo hasta hallar un nombre libre
                if (!traer(u, f, (imagen ? TOPE_IMAGEN : TOPE_ARCHIVOS) - total)) throw new IOException("demasiado grande o ilegible");
                total += f.length(); n++;
                if (imagen) break;
            }
            if (n == 0) return;
            if (g != generacion.get()) throw new IOException("obsoleto");   // llego un clip mas nuevo mientras se copiaba
            synchronized (Agente.class) { clipVisto = null; System.out.println((imagen ? "clipimg " : "clipfiles ") + id); System.out.flush(); }
        } catch (Exception e) {
            Log.w(TAG, "clip archivos", e);
            java.io.File[] fs = d.listFiles(); if (fs != null) for (java.io.File f : fs) f.delete();
            d.delete();
        }
    }

    static void encolar(String k, String v) {   // con cerrojo; antes de "listo" o sin sesión se descarta (barrera)
        if (sesion == null || !sincronizado) return;
        pendientes.put(k, v);
        cerrojo.notifyAll();
    }

    // Único hilo que escribe al Visor. Si falla, cierra el socket entero: el lector se desbloquea y reconecta.
    static void escritor() {
        for (;;) {
            String k, v; Socket s;
            synchronized (cerrojo) {
                try {
                    while (sesion == null || pendientes.isEmpty()) cerrojo.wait();
                    k = pendientes.keySet().iterator().next();
                    long falta = k.equals("bri") ? ultimoBri + 200 - System.currentTimeMillis() : 0;
                    if (falta > 0) { cerrojo.wait(falta); continue; }   // entretanto, un brillo nuevo reemplaza al pendiente
                    v = pendientes.remove(k);
                    s = sesion;
                    if (k.equals("bri")) ultimoBri = System.currentTimeMillis();
                } catch (InterruptedException e) { return; }
            }
            try { s.getOutputStream().write((k + " " + v + "\n").getBytes(StandardCharsets.UTF_8)); Log.i(TAG, "-> " + k + (k.equals("clip") ? " (" + v.length() + " c)" : " " + v)); }
            catch (IOException e) { try { s.close(); } catch (IOException x) { } }
        }
    }

    // Órdenes del launcher (pantalla dividida, Recientes, isla...): Android 17 solo deja algunas a su propio launcher o al
    // shell de WM. Socket local "surfacedual.agente" (espacio abstracto): el kernel da el uid del otro extremo (SO_PEERCRED),
    // así que el agente solo atiende al uid del launcher y el launcher solo cree a uid 0 (otra app pudo quedarse el nombre).
    // Sin clave en los archivos del launcher ni /proc/net (revisión de seguridad 17/11). "orden args" -> "ok[ datos]".
    static final String SOCKET = "surfacedual.agente";

    static final java.util.concurrent.ExecutorService colaLauncher = java.util.concurrent.Executors.newSingleThreadExecutor();
    static void dividir() {
        for (;;) {
            try (android.net.LocalServerSocket ss = new android.net.LocalServerSocket(SOCKET)) {
                for (;;) {
                    android.net.LocalSocket c = ss.accept();
                    // Primero quién llama; las del launcher se atienden en orden, en un solo hilo, sin descartar ninguna.
                    boolean esLauncher;
                    try { esLauncher = c.getPeerCredentials().getUid() == uidLauncher(); }
                    catch (Exception e) { esLauncher = false; }
                    if (!esLauncher) { c.close(); continue; }
                    colaLauncher.execute(() -> { try { atender(c); } catch (Throwable e) { Log.w(TAG, "launcher", e); try { c.close(); } catch (IOException x) { } } });
                }
            } catch (IOException e) { Log.w(TAG, "sin socket " + SOCKET + ", reintento en 15 s", e); }   // otra app lo ocupa: el launcher no la cree
            try { Thread.sleep(15000); } catch (InterruptedException e) { return; }
        }
    }

    static int uidLauncher() throws Exception {   // en cada conexión: sobrevive a reinstalar el launcher
        Object pm = Class.forName("android.app.ActivityThread").getMethod("getPackageManager").invoke(null);
        return (int) pm.getClass().getMethod("getPackageUid", String.class, long.class, int.class).invoke(pm, "com.surfacedual.launcher", 0L, 0);
    }

    // "minis" tarda ~1,6 s (sonda S6) y la vista previa de la Barra la pide al pasar el ratón: va en su propia cola para que traer, colocar o
    // minimizar no esperen detrás. Una en curso y otra esperando; una tercera se cierra sin "ok" (el launcher sigue con las que tiene en disco).
    static final java.util.concurrent.ExecutorService colaMinis = java.util.concurrent.Executors.newSingleThreadExecutor();
    static final java.util.concurrent.Semaphore huecosMinis = new java.util.concurrent.Semaphore(2);
    static void atender(android.net.LocalSocket c) throws Exception {
        c.setSoTimeout(2000);
        String l = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.US_ASCII)).readLine();
        if (l != null && l.startsWith("minis")) {
            if (!huecosMinis.tryAcquire()) { c.close(); return; }
            colaMinis.execute(() -> { try { responder(c, l); } catch (Exception e) { Log.w(TAG, "launcher", e); } finally { huecosMinis.release(); } });
            return;
        }
        responder(c, l);
    }
    static void responder(android.net.LocalSocket c, String l) throws Exception {
        try (android.net.LocalSocket x = c) {
            String r = l == null || l.isEmpty() ? null : ejecutar(l.split(" "));
            if (r != null) x.getOutputStream().write(("ok" + r + "\n").getBytes(StandardCharsets.US_ASCII));   // sin "ok" (desconocida o fallida), el launcher hace lo suyo
        }
    }

    // Órdenes del launcher. Devuelve null (sin "ok"), "" o " datos".
    static String ejecutar(String[] p) throws Exception {
        if (p[0].equals("dividir") && p.length == 2 && p[1].matches("[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+")) {
            String comp = p[1], pkg = comp.substring(0, comp.indexOf('/'));
            // 28/11: con una división ya activa la tarea de antes está en una mitad y Shell lanza "taskId is in split" (SystemUI se cae): se sale antes de abrir la app
            final String wm = "dumpsys activity service SystemUIService WMShell";
            if (sh(wm).contains("isSplitActive=true")) {
                int f = tareaFrente();
                if (f > 0) sh(wm + " splitscreen exitSplitScreen " + f + " >/dev/null 2>&1");
                for (int i = 0; i < 8 && sh(wm).contains("isSplitActive=true"); i++) Thread.sleep(125);
            }
            sh("am start -W -n " + comp.replace("$", "\\$") + " -a android.intent.action.MAIN -c android.intent.category.LAUNCHER");
            // tareas de arriba abajo: la primera que no sea esta app ni el launcher es la que se usaba antes
            // 28/11: se espera (hasta 1,5 s) a que la app destino esté visible; si no, Shell deshace la división y queda una mitad negra
            String otra = null; boolean visible = false;
            for (int i = 0; i < 6 && !visible; i++) {
                if (i > 0) Thread.sleep(250);
                otra = null;
                for (String t : sh("am stack list").split("\n")) {
                    t = t.trim();
                    int k = t.indexOf(':');
                    if (!t.startsWith("taskId=") || k <= 7 || t.startsWith("taskId=0:") || t.contains("com.surfacedual.launcher/")) continue;
                    if (t.contains(" " + pkg + "/")) visible |= t.contains("visible=true");
                    else if (otra == null) otra = t.substring(7, k);
                }
            }
            if (!visible) Log.w(TAG, "dividir " + comp + ": la app no llegó al frente, sin dividir");
            else if (otra != null) sh(wm + " splitscreen moveToSideStage " + otra + " 0 >/dev/null 2>&1");
            Log.i(TAG, "dividir " + comp + " junto a la tarea " + otra);
        } else if (p[0].equals("traer") && p.length == 2 && p[1].matches("[A-Za-z0-9_.]+")) {
            if (!traer(p[1])) return null;   // sin tarea de esa app: el launcher la abre como siempre
        } else if (p[0].equals("dormir") && p.length == 1) {
            sh("input keyevent 223");   // KEYCODE_SLEEP
            Log.i(TAG, "dormir");
        } else if (p[0].equals("discover") && p.length == 2 && p[1].matches("[01]")) {
            discoverAbierto = p[1].equals("1");   // (la racha es solo del hilo lector) el launcher avisa: la superposición de Google (Discover) está abierta del todo o no
        } else if (p[0].equals("tareas") && p.length == 1) {
            return " " + tareas(true);
        } else if (p[0].equals("minis") && (p.length == 1 || p.length == 2 && p[1].matches("[A-Za-z0-9_.,]+"))) {
            // "minis [paquetes que el launcher ya tiene en disco]": responde " paquete:jpeg-base64 ..." con las nuevas
            return minis(tareas(false), p.length == 2 ? java.util.Arrays.asList(p[1].split(",")) : java.util.Collections.emptyList());
        } else if (p[0].equals("cerrar") && p.length == 2 && p[1].matches("[A-Za-z0-9_.]+|\\*")) {
            cerrar(p[1]);
        } else if (p[0].equals("ajuste") && p.length == 3 && p[1].matches("wifi|bt|avion|ahorro") && p[2].matches("on|off")) {
            ajuste(p[1], p[2]);
        } else if (p[0].equals("asa") && p.length == 4 && p[1].matches("[din]") && p[2].matches("[0-9]{1,5}") && p[3].matches("[0-9]{1,5}")) {
            // Panel Edge del launcher: dónde está su asa (d = borde derecho, i = izquierdo, n = sin asa). Al visor por 4449.
            synchronized (cerrojo) { asa = p[1].equals("n") ? "off" : p[1] + "," + p[2] + "," + p[3]; encolar("asa", asa); }   // formato de Enlace.cs
            // Guardada: si el agente se reinicia, la reenvía al conectar el visor (revisión Gemini/Kimi 17/11).
            try { java.nio.file.Files.write(java.nio.file.Paths.get(ASA), asa.getBytes(StandardCharsets.US_ASCII)); } catch (IOException e) { Log.w(TAG, "asa: " + e); }
        } else if (p[0].equals("isla") && (p.length == 2 && p[1].equals("off") || p.length == 5 && (p[1] + p[2] + p[3] + p[4]).matches("[0-9]{4,20}"))) {
            // Isla del launcher: dónde tomar sus toques (u "off"). Al visor por 4449, formato de Enlace.cs.
            synchronized (cerrojo) { isla = p.length == 2 ? "off" : p[1] + "," + p[2] + "," + p[3] + "," + p[4]; encolar("isla", isla); }
        } else if (p[0].equals("desinstalar") && p.length == 2 && p[1].matches("[A-Za-z0-9_.]+")) {
            // Solo apps instaladas por el usuario (pm list packages -3): una del sistema no se toca aunque la pida el launcher.
            if (!java.util.Arrays.asList(sh("pm list packages -3 " + p[1]).split("\\s+")).contains("package:" + p[1])) return null;
            String res = sh("pm uninstall " + p[1], 60).trim();
            Log.i(TAG, "desinstalar " + p[1] + ": " + res);
            if (!res.startsWith("Success")) return null;
        } else if (p[0].equals("volver") && p.length == 2 && p[1].matches("windows|apagar")) {
            // Suspender/Apagar del launcher cuando su conexión directa con el visor (4445) está caída: por la sesión 4449.
            synchronized (cerrojo) { if (!sincronizado) return null; encolar("volver", p[1]); }
        } else if (p[0].equals("ventanas") && p.length == 1) {
            return " " + (barraVista.isEmpty() ? "visible" : barraVista) + " " + (asaVista.isEmpty() ? "no" : asaVista);   // la isla al arrancar
        } else if (p[0].equals("tema") && p.length == 2 && p[1].matches("oscuro|claro")) {
            sh("cmd uimode night " + (p[1].equals("oscuro") ? "yes" : "no"));   // tema de Android (lo pide Ajustes de inicio)
            Log.i(TAG, "tema " + p[1]);
        } else if (p[0].equals("lectura") && p.length == 2 && p[1].matches("on|off")) {
            lectura(p[1].equals("on"));
        } else if (p[0].equals("imprimir") && p.length == 2 && p[1].matches("[0-9a-f]{12}")) {
            // Del PrintService del launcher: sus archivos en /sdcard/.SurfaceDual/<id> pasan a Intercambio (9P) y Windows imprime.
            java.io.File o = new java.io.File("/sdcard/.SurfaceDual", p[1]), d = new java.io.File(RAIZ_INTERC, p[1]);
            java.io.File pdf = new java.io.File(o, "trabajo.pdf"), txt = new java.io.File(o, "trabajo.txt");
            boolean encolado = false;
            try {
                if (!pdf.isFile() || !txt.isFile() || pdf.length() > TOPE_ARCHIVOS || txt.length() > 1024) return null;
                synchronized (cerrojo) { if (!sincronizado) return null; }   // sin Windows no se copia nada
                d.mkdirs();
                copiar(txt, new java.io.File(d, "trabajo.txt"), 1024);
                copiar(pdf, new java.io.File(d, "trabajo.pdf"), TOPE_ARCHIVOS);   // contando bytes: el original puede crecer mientras se copia
                synchronized (cerrojo) { if (!sincronizado) return null; encolar("imprimir", p[1]); encolado = true; }
            } finally {
                pdf.delete(); txt.delete(); o.delete();
                if (!encolado) { new java.io.File(d, "trabajo.pdf").delete(); new java.io.File(d, "trabajo.txt").delete(); d.delete(); }   // lo que no llego a Windows no se queda en Intercambio
            }   // acepte o rechace, el original no se queda en el almacenamiento de Android
        } else if (p[0].equals("colocar") && String.join(" ", p).matches("colocar [0-9]{1,9}( [0-9]{1,5}){4}")) {
            // Panel de diseños del launcher (§6.3): "colocar <taskId> <l> <t> <r> <b>", separados por espacios como "cmd activity task resize" (sonda S2)
            if (!colocar(Integer.parseInt(p[1]), new android.graphics.Rect(Integer.parseInt(p[2]), Integer.parseInt(p[3]), Integer.parseInt(p[4]), Integer.parseInt(p[5])))) return null;
        } else if (p[0].equals("minimizar") && p.length == 2 && p[1].matches("[0-9]{1,9}")) {
            if (!minimizar(Integer.parseInt(p[1]))) return null;   // clic en la enfocada de la Barra; sin "ok", el launcher no cambia nada
        } else if (p[0].equals("escritorio") && p.length == 2 && p[1].matches("on|off")) {
            escritorio(p[1].equals("on"), pedidosEscritorio.incrementAndGet());   // botón de ajustes rápidos del launcher
            return " " + (escritorio ? "on" : "off");   // lo observado, no lo pedido
        } else if (p[0].equals("estado") && p.length == 1) {
            String lec = lectura() ? "on" : "off";
            synchronized (cerrojo) { return " bt=" + btWindows + " wifi=" + wifiWindows + " lectura=" + lec + " escritorio=" + (escritorio ? "on" : "off"); }
        } else {
            return null;
        }
        return "";
    }

    static final java.util.concurrent.Semaphore lectores = new java.util.concurrent.Semaphore(4);   // lecturas de Intercambio a la vez: el invitado no apila hilos de root

    /** Lee un archivo regular (sin seguir enlaces) de Intercambio/<id>, de como mucho max bytes; null si no lo es. El invitado controla ese disco. */
    static String leerInterc(String id, String nombre, int max) throws java.io.IOException {
        java.nio.file.Path f = java.nio.file.Paths.get(RAIZ_INTERC, id, nombre);
        if (!java.nio.file.Files.isRegularFile(f, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return null;
        byte[] b = new byte[max + 1]; int n = 0, k;
        try (java.io.InputStream in = java.nio.file.Files.newInputStream(f, java.nio.file.LinkOption.NOFOLLOW_LINKS)) { while (n < b.length && (k = in.read(b, n, b.length - n)) > 0) n += k; }
        return n > max ? null : new String(b, 0, n, StandardCharsets.UTF_8);
    }

    /** Orden de panel al launcher (OrdenPanel) con IActivityManager.broadcastIntentWithFeature: 3 enteros = resultCode, appOp, userId. */
    static boolean panel(String cual) { return alLauncher("cual", cual); }

    /** Aviso a OrdenPanel del launcher (extra clave=valor) por binder; su permiso DUMP solo lo tienen root y shell. */
    static boolean alLauncher(String clave, String valor) {
        return difundir(new android.content.Intent("com.surfacedual.launcher.PANEL")
                .setClassName("com.surfacedual.launcher", "com.surfacedual.launcher.OrdenPanel").putExtra(clave, valor), clave);
    }
    /** Ventana de apps del launcher (contrato con él: am broadcast -a com.surfacedual.launcher.VENTANA_APPS -n com.surfacedual.launcher/.OrdenPanel). */
    static boolean ventanaApps() {
        // Solo llega a OrdenPanel por componente (receptor del manifiesto protegido con DUMP: root, shell, sistema), en primer plano.
        if (difundir(new android.content.Intent("com.surfacedual.launcher.VENTANA_APPS").setClassName("com.surfacedual.launcher", "com.surfacedual.launcher.OrdenPanel"), "apps")) return true;
        try { sh("cmd activity broadcast --receiver-foreground -a com.surfacedual.launcher.VENTANA_APPS -n com.surfacedual.launcher/.OrdenPanel"); return true; } catch (Exception e) { Log.w(TAG, "apps: " + e); return false; }
    }
    /** true si lo que tiene el foco es el inicio (tarea HOME), no una app ni Recientes. */
    static boolean enInicio() {
        try {
            Object atm = atm(), ti = atm.getClass().getMethod("getFocusedRootTaskInfo").invoke(atm);
            if (ti == null) return false;
            Object w = ti.getClass().getField("configuration").get(ti);
            return entero(w.getClass().getField("windowConfiguration").get(w), "getActivityType") == 2;   // ACTIVITY_TYPE_HOME
        } catch (Throwable e) { Log.w(TAG, "en inicio: " + e); return false; }
    }
    static boolean difundir(android.content.Intent i, String clave) {
        try {
            i.addFlags(android.content.Intent.FLAG_RECEIVER_FOREGROUND);
            Object am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
            for (java.lang.reflect.Method m : am.getClass().getMethods()) {
                if (!m.getName().equals("broadcastIntentWithFeature")) continue;
                Class<?>[] t = m.getParameterTypes();
                Object[] v = new Object[t.length];
                int[] enteros = { 0, -1, 0 };   // resultCode, appOp (ninguno), userId 0
                int e = 0;
                for (int k = 0; k < t.length; k++) {
                    if (t[k] == android.content.Intent.class) v[k] = i;
                    else if (t[k] == int.class) { if (e == 3) return false; v[k] = enteros[e++]; }
                    else if (t[k] == boolean.class) v[k] = false;
                }
                if (e != 3) return false;   // otra firma: que lo haga cmd
                m.invoke(am, v);
                return true;
            }
        } catch (Throwable e) { Log.w(TAG, "al launcher " + clave + ": " + e); }
        return false;
    }

    // Micrófono y cámara en uso (como el punto verde/naranja de Android): IAppOpsService.startWatchingActive desde root;
    // cada cambio se comprueba con isOperationActive (no depende del orden de los campos del aviso) y va a la isla.
    // Isla (17/11): la barra de estado oculta (vídeo a pantalla completa) y el asa de ventanas de Android (arriba en el centro
    // de las apps) no se ven desde la ventana superpuesta del launcher. SurfaceFlinger avisa de cada cambio de ventanas
    // (WindowInfosListenerForTest, sin sondeo; uid 0 tiene ACCESS_SURFACE_FLINGER): solo se manda al launcher lo que cambia.
    static volatile String barraVista = "", asaVista = "";
    static Object ventanasOyente;
    static java.lang.reflect.Field[] campos;   // de WindowInfo: displayId, isVisible, name, bounds
    // Rotación real (IRotationWatcher, por aviso): la que el visor usa para girar sus zonas de gestos.
    static void oirGiro() throws Exception {
        Object wm = servicio("window", "android.view.IWindowManager");
        Object cb = oyente("android.view.IRotationWatcher", d -> { synchronized (cerrojo) { giro = "" + d.readInt(); encolar("giro", giro); } });
        int r = (int) wm.getClass().getMethod("watchRotation", Class.forName("android.view.IRotationWatcher"), int.class).invoke(wm, cb, 0);
        synchronized (cerrojo) { giro = "" + r; encolar("giro", giro); }
    }

    // Bloqueado: cada 30 s mira si suena algo; dos veces seguidas en silencio = "reposo" (el visor pausa la VM si sigue bloqueado).
    static Thread reposo;
    static synchronized void vigilarReposo() {
        if (reposo != null && reposo.isAlive()) return;
        reposo = new Thread(() -> {
            int mudo = 0;
            try {
                java.lang.reflect.Method activo = Class.forName("android.media.AudioSystem").getMethod("isStreamActive", int.class, int.class);
                while (bloqueo) {
                    Thread.sleep(30000);
                    mudo = (Boolean) activo.invoke(null, 3 /* STREAM_MUSIC */, 0) ? 0 : mudo + 1;
                    if (mudo >= 2 && bloqueo) { synchronized (cerrojo) { encolar("reposo", "1"); } return; }
                }
            } catch (Throwable e) { Log.w(TAG, "reposo: " + e); }
        });
        reposo.setDaemon(true);
        reposo.start();
    }

    static void oirVentanas() throws Exception {
        Class<?> c = Class.forName("android.window.WindowInfosListenerForTest");
        java.util.function.Consumer<java.util.List<?>> alCambiar = lista -> {
            try {
                boolean barra = false;
                String asa = "no";
                java.util.HashSet<String> vis = new java.util.HashSet<>();
                for (Object w : lista) {
                    if (campos == null) { Class<?> k = w.getClass(); campos = new java.lang.reflect.Field[] { k.getField("displayId"), k.getField("isVisible"), k.getField("name"), k.getField("bounds") }; }
                    if (campos[0].getInt(w) != 0) continue;
                    String n = String.valueOf(campos[2].get(w));
                    android.graphics.Rect r = (android.graphics.Rect) campos[3].get(w);
                    if (r == null) continue;
                    // Oculta (pantalla completa) la barra sube fuera de la pantalla: [0,-48][2880,0] y NOT_VISIBLE (medido 17/11)
                    if (n.endsWith(" StatusBar")) { barra |= campos[1].getBoolean(w) && r.bottom > 0; continue; }
                    if (campos[1].getBoolean(w)) vis.add(n);
                    if (!campos[1].getBoolean(w)) continue;
                    // El asa de WM Shell: ventana pequeña arriba en el centro (nombre medido con dumpsys input en la prueba)
                    else if (n.toLowerCase(java.util.Locale.ROOT).matches(".*(caption|app.?handle).*") && r.top < 100 && r.width() < 800) asa = r.left + "," + r.right;
                }
                ventanasVisibles = vis;
                String b = barra ? "visible" : "oculta";
                if (!b.equals(barraVista)) { barraVista = b; alLauncher("isla", "barra " + b); Log.i(TAG, "barra de estado " + b); }
                if (!asa.equals(asaVista)) { asaVista = asa; alLauncher("isla", "manija " + asa); Log.i(TAG, "asa de Android " + asa); }
            } catch (Throwable e) { Log.w(TAG, "ventanas: " + e); }   // una excepción aquí, en un hilo de binder, tiraba el agente
        };
        ventanasOyente = c.getConstructor().newInstance();   // guardado: sin referencia el recolector lo borraba y dejaban de llegar avisos (medido 17/11)
        c.getMethod("addWindowInfosListener", java.util.function.Consumer.class).invoke(ventanasOyente, alCambiar);
        Log.i(TAG, "oyendo ventanas (barra de estado y asa de Android)");
    }


    // Pantalla negra al encadenar actividades (3DMark, 29/11): dos transiciones OPEN del Shell se pisan y la hoja Task queda oculta en
    // SurfaceFlinger aunque WM dé la actividad por visible; un TO_FRONT posterior lo arregla. Aquí: tras 600 ms sin cambios en la pila,
    // si la tarea enfocada (pantalla completa) no tiene ninguna ventana visible en dos muestras, se trae otra vez al frente.
    static volatile java.util.Set<String> ventanasVisibles = java.util.Collections.emptySet();
    static final Object cerrojoVig = new Object();
    static long vigEvento;   // instante (ms) del último aviso de la pila; 0 = nada pendiente
    static Object vigOyente;
    static final Object cerrojoBarra = new Object();
    static long barraEvento;   // instante del último cambio de la pila con el modo puesto; 0 = nada pendiente
    static void avisarBarra() { synchronized (cerrojoBarra) { barraEvento = ahoraMs(); cerrojoBarra.notifyAll(); } }
    static long ahoraMs() { return System.nanoTime() / 1000000; }
    static int entero(Object o, String m) throws Exception { return (Integer) o.getClass().getMethod(m).invoke(o); }

    static void vigilarTareas() throws Exception {
        Object atm = atm();
        Class<?> ci = Class.forName("android.app.ITaskStackListener");
        vigOyente = Class.forName("android.app.ITaskStackListener$Stub").getMethod("asInterface", IBinder.class).invoke(null, new Binder() {
            @Override protected boolean onTransact(int c, Parcel d, Parcel r, int f) throws android.os.RemoteException {   // métodos oneway: cualquiera avisa
                if (c > 0x00ffffff) return super.onTransact(c, d, r, f);   // INTERFACE/PING/DUMP: del sistema
                synchronized (cerrojoVig) { vigEvento = ahoraMs(); cerrojoVig.notifyAll(); }
                if (escritorio || reservaPendiente) avisarBarra();   // fuera del modo no hay Barra: solo el reintento de la reserva
                return true;
            }
        });
        atm.getClass().getMethod("registerTaskStackListener", ci).invoke(atm, vigOyente);
        Thread h = new Thread(() -> {
            java.util.HashMap<Integer, Long> hechas = new java.util.HashMap<>();
            for (;;) try {
                long falta;
                synchronized (cerrojoVig) { while (vigEvento == 0) cerrojoVig.wait(); falta = vigEvento + 600 - ahoraMs(); if (falta <= 0) vigEvento = 0; }   // vence y se consume en el mismo bloque: un aviso nuevo no se pierde
                if (falta > 0) { Thread.sleep(falta); continue; }   // sigue habiendo cambios: de nuevo desde el último
                reparar(atm, hechas);
            } catch (InterruptedException e) { return; } catch (Throwable e) { Log.w(TAG, "vigilante: " + e); }
        });
        h.setDaemon(true);
        h.start();
        Log.i(TAG, "vigilante de pantalla negra activo");
        Thread b = new Thread(() -> {   // Barra del modo escritorio: "tareas" tras 200 ms sin cambios de la pila (contrato §4)
            String ultima = "";
            for (;;) try {
                long falta;
                synchronized (cerrojoBarra) { while (barraEvento == 0) cerrojoBarra.wait(); falta = barraEvento + 200 - ahoraMs(); if (falta <= 0) barraEvento = 0; }
                if (falta > 0) { Thread.sleep(falta); continue; }
                if (reservaPendiente) synchronized (cerrojoEscritorio) { reconciliar(); anunciarEscritorio(false); }   // sin despertar este hilo: esta vuelta ya manda las tareas (Codex r7-r8)
                if (!escritorio) { ultima = ""; continue; }   // salió del modo durante los 200 ms: nada; al volver se manda entera
                alDesk(atm);
                String t = tareas(true);
                if (!t.equals(ultima) && alLauncher("tareas", t)) ultima = t;
            } catch (InterruptedException e) { return; } catch (Throwable e) { Log.w(TAG, "barra: " + e); }
        });
        b.setDaemon(true);
        b.start();
    }

    // Modo escritorio sin desk activa y una app normal enfocada a pantalla completa: se coloca en una desk. Pasa tras reiniciarse SystemUI
    // (medido 5/12: activeDesk=null y todo abría a pantalla completa, sin barra de título; traerla sola no basta: handleRequest result=null).
    // Sin ids de desk (uno caducado tumba SystemUI, medido 3/12 y 5/12): volver a poner el modo de la pantalla y traer la tarea hace que
    // WMShell la coloque en una desk que activa él (medido 5/12). Con la desk activa no se toca: esa pantalla completa la pidió el usuario.
    static final java.util.Map<Integer, Long> deskIntento = new java.util.HashMap<>();   // tarea -> último intento (ms)
    static void alDesk(Object atm) throws Exception { synchronized (cerrojoEscritorio) {
        Object[] t = enfocada(atm);
        if (!escritorio || reservaPendiente || t == null || ahoraMs() - deskIntento.getOrDefault((Integer) t[0], -10000L) < 10000) return;   // como mucho uno cada 10 s por tarea (Codex r2)
        if (!sh(WMSHELL + " dump", 5).contains("activeDesk=null")) return;
        Object[] u = enfocada(atm);   // el volcado tarda: si cambió el foco, la siguiente ronda decide (Codex r2)
        if (u == null || !u[0].equals(t[0])) return;
        deskIntento.put((Integer) t[0], ahoraMs());
        try { ponerModoPantalla(1); }
        finally {
            try { ponerModoPantalla(5); }
            catch (Exception e) {
                try { ponerModoPantalla(5); }   // nunca se queda en 1: un reintento (Codex r3)
                catch (Exception e2) { reconciliar(); anunciarEscritorio(false); throw e2; }   // ni así: estado, reserva y aviso siguen al modo real (Codex r7)
            }
        }
        int r = (int) atm.getClass().getMethod("startActivityFromRecents", int.class, android.os.Bundle.class).invoke(atm, (Integer) t[0], null);
        Log.i(TAG, "a una desk: " + t[1] + " tarea " + t[0] + " -> " + r);
    } }

    /** Enciende o apaga el overlay del modo escritorio y comprueba que quedó así (cmd overlay no falla con código); un reintento. */
    static boolean reserva(boolean on) throws Exception {
        for (int i = 0; i < 2; i++) {
            sh("cmd overlay " + (on ? "enable " : "disable ") + RESERVA);
            if (sh("cmd overlay list android").contains((on ? "[x] " : "[ ] ") + RESERVA)) return true;
        }
        Log.w(TAG, "overlay " + RESERVA + " no quedó " + (on ? "encendido" : "apagado"));
        return false;
    }
    static volatile boolean reservaPendiente;   // la reserva no quedó como el modo: el hilo de la Barra lo reintenta en el siguiente cambio de tareas (Codex r5)
    /** Lee el modo una vez y lo siguen `escritorio` y la reserva (Codex r6); si no se puede leer o la reserva no queda, queda pendiente
     *  y alDesk no fuerza nada mientras tanto. Nunca lanza. */
    static void reconciliar() {
        synchronized (cerrojoEscritorio) {
            try { escritorio = enEscritorio(); } catch (Exception x) { reservaPendiente = true; Log.w(TAG, "escritorio: sin leer el modo: " + x); return; }
            try { reservaPendiente = !reserva(escritorio); } catch (Exception x) { reservaPendiente = true; Log.w(TAG, "escritorio: reserva: " + x); }
        }
    }

    /** Tarea enfocada: {taskId, paquete} si es de pantalla completa y normal (no inicio, recientes ni PiP); si no, null. */
    static Object[] enfocada(Object atm) throws Exception {
        Object ti = atm.getClass().getMethod("getFocusedRootTaskInfo").invoke(atm);
        if (ti == null) return null;
        Object w = ti.getClass().getField("configuration").get(ti);
        w = w.getClass().getField("windowConfiguration").get(w);
        if (entero(w, "getWindowingMode") != 1 /* FULLSCREEN: sin división, libres ni PiP */ || entero(w, "getActivityType") != 1 /* STANDARD */) return null;
        android.content.ComponentName cn = (android.content.ComponentName) ti.getClass().getField("topActivity").get(ti);
        return cn == null ? null : new Object[] { ti.getClass().getField("taskId").get(ti), cn.getPackageName() };
    }

    static void reparar(Object atm, java.util.HashMap<Integer, Long> hechas) throws Exception {
        if (bloqueo) return;
        Object[] t = enfocada(atm);
        if (t == null) return;
        int id = (Integer) t[0]; String pkg = (String) t[1];
        Long ant = hechas.get(id);
        if (ant != null && ahoraMs() - ant < 5000) return;   // un reintento por tarea cada 5 s
        if (visible(pkg)) return;
        Thread.sleep(300);
        Object[] u = enfocada(atm);   // el foco cambió mientras tanto: no es esta tarea
        if (u == null || (Integer) u[0] != id || visible(pkg)) return;
        synchronized (cerrojoVig) { if (vigEvento != 0) return; }   // llegó otro cambio de la pila: la nueva ronda decide
        hechas.put(id, ahoraMs());
        int r = (int) atm.getClass().getMethod("startActivityFromRecents", int.class, android.os.Bundle.class).invoke(atm, id, null);
        Log.w(TAG, "pantalla negra: " + pkg + " tarea " + id + " sin ventana visible, traída al frente -> " + r);
    }

    static boolean visible(String pkg) { for (String n : ventanasVisibles) if (n.contains(pkg)) return true; return false; }
    static void oirPrivacidad() throws Exception {
        Object ops = servicio("appops", "com.android.internal.app.IAppOpsService");
        java.lang.reflect.Method activa = ops.getClass().getMethod("isOperationActive", int.class, int.class, String.class);
        Object cb = oyente("com.android.internal.app.IAppOpsActiveCallback", d -> {
            try {
                int op = d.readInt(), uid = d.readInt();
                String pkg = d.readString();
                if (pkg == null || !pkg.matches("[A-Za-z0-9_.]+")) return;
                boolean si = (Boolean) activa.invoke(ops, op, uid, pkg);
                alLauncher("isla", (op == 26 ? "cam " : "mic ") + pkg + (si ? " 1" : " 0"));
            } catch (Exception e) { Log.w(TAG, "privacidad: " + e); }
        });
        Class<?> ci = Class.forName("com.android.internal.app.IAppOpsActiveCallback");
        ops.getClass().getMethod("startWatchingActive", int[].class, ci).invoke(ops, new int[] { 26 /* OP_CAMERA */, 27 /* OP_RECORD_AUDIO */ }, cb);
        Log.i(TAG, "privacidad: oyendo micrófono y cámara");
    }

    /** Abre la app como al tocar su icono; false si no está o falla. Por componente: un "am start" solo con el paquete exige CATEGORY_DEFAULT. */
    static boolean abrir(String paquete) {
        try {
            return sh("c=$(cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER " + paquete + " | tail -n 1); "
                + "case \"$c\" in */*) am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n \"$c\" && echo sd_abierta;; esac").contains("sd_abierta");
        } catch (Exception e) { Log.w(TAG, "abrir " + paquete + ": " + e); return false; }
    }

    static Object im; static java.lang.reflect.Method inyectar;
    static synchronized boolean inyectar(android.view.InputEvent e) throws Exception {
        if (inyectar == null) {
            im = Class.forName("android.hardware.input.InputManagerGlobal").getMethod("getInstance").invoke(null);
            inyectar = im.getClass().getMethod("injectInputEvent", android.view.InputEvent.class, int.class);
        }
        return (Boolean) inyectar.invoke(im, e, 0);   // 0 = INJECT_INPUT_EVENT_MODE_ASYNC
    }

    /** Rueda de Windows "rueda x,y,meta v,h" (1/120 de muesca): como "input mouse scroll", a lo que hay en ese punto; sin ratón Android no
     *  dibuja cursor ni cambia de configuración. */
    // Discover de Google abierto: es una ventana de Google encima del inicio y el ACTION_SCROLL inyectado va a ella, no al inicio, que no lo
    // ve (F7/plan/selector_apps.md §1; hipótesis del código, sin medir con dumpsys input: la VM estaba en pausa). Dos dedos hacia la izquierda
    // (1 muesca horizontal en la racha) = cerrarla como al soltar el dedo; el resto de esa racha no se inyecta. Solo con el inicio enfocado.
    static volatile boolean discoverAbierto;
    static int rachaH; static long rachaT;   // solo el hilo lector (rueda)
    static boolean cerrarDiscover(int v, int h, int meta) {
        long t = android.os.SystemClock.uptimeMillis();
        if (t - rachaT > 300) rachaH = 0;   // otra racha
        rachaT = t;
        int izquierda = (meta & 4) != 0 ? -h : h;   // sentido de Windows: dedos a la izquierda = h positivo (salvo panel invertido)
        boolean lateral = Math.abs(h) > Math.abs(v);   // la racha decide; 1,5x por línea dejaba pasar a Google las líneas algo diagonales (F7/plan/dos_dedos_fiable.md P4)
        if (rachaH < 0) { if (!lateral || izquierda > 0) return lateral; rachaH = 0; }   // consumida: se traga la inercia, no un gesto a la derecha
        if (!discoverAbierto) { rachaH = 0; return false; }
        if (!lateral) return false;   // lo vertical se inyecta y no corta la racha
        if (izquierda <= 0) { rachaH = 0; return false; }   // hacia la derecha: otra cosa
        rachaH += izquierda;
        if (rachaH < 120) return false;
        if (!enInicio()) { rachaH = 0; Log.w(TAG, "discover: inicio sin foco"); return false; }   // no comerse los dos dedos de otra app; sin borrar el aviso: el launcher no lo repite
        rachaH = -1;
        ORDENES.execute(() -> { if (!alLauncher("discover", "cerrar")) try { sh("cmd activity broadcast --receiver-foreground -n com.surfacedual.launcher/.OrdenPanel --es discover cerrar"); } catch (Exception e) { Log.w(TAG, "discover: " + e); } });
        return true;
    }
    static void rueda(String l) throws Exception {
        if (!l.matches("rueda [0-9]{1,5},[0-9]{1,5},[0-9]{1,4} -?[0-9]{1,5},-?[0-9]{1,5}")) return;
        String[] c = l.substring(6).split("[ ,]");
        if (cerrarDiscover(Integer.parseInt(c[3]), Integer.parseInt(c[4]), Integer.parseInt(c[2]))) return;
        android.view.MotionEvent.PointerProperties pp = new android.view.MotionEvent.PointerProperties();
        pp.toolType = android.view.MotionEvent.TOOL_TYPE_MOUSE; pp.id = 0;   // sin id (-1) InputDispatcher rechazaba TODOS: "invalid pointer id -1" (medido 2/12)
        android.view.MotionEvent.PointerCoords pc = new android.view.MotionEvent.PointerCoords();
        pc.x = Integer.parseInt(c[0]); pc.y = Integer.parseInt(c[1]);
        pc.setAxisValue(android.view.MotionEvent.AXIS_VSCROLL, Integer.parseInt(c[3]) / 120f);
        pc.setAxisValue(android.view.MotionEvent.AXIS_HSCROLL, Integer.parseInt(c[4]) / 120f);
        int meta = Integer.parseInt(c[2]);
        if ((meta & 4) != 0) pc.setAxisValue(android.view.MotionEvent.AXIS_GENERIC_1, 1);   // panel táctil con la dirección invertida en Windows: el launcher saca el sentido de los dedos; las apps no miran este eje
        long t = android.os.SystemClock.uptimeMillis();
        android.view.MotionEvent e = android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_SCROLL, 1,
                new android.view.MotionEvent.PointerProperties[]{pp}, new android.view.MotionEvent.PointerCoords[]{pc}, meta & 0x1003 /* Mayús, Alt, Ctrl */, 0, 1, 1, 0, 0,
                android.view.InputDevice.SOURCE_MOUSE, 0);   // solo MOUSE: con MOUSE|TOUCHSCREEN el cursor queda en NaN y no llega a ninguna ventana (medido); el modo táctil sigue puesto
        try { inyectar(e); } finally { e.recycle(); }
    }

    // Ratón real del Visor (F7/plan/escritorio_112_tandaCD.md; protocolo en escritorio_112_tandaFG.md §1): "raton e;e;..." en orden.
    // der = botón secundario inyectado como SOURCE_MOUSE (menú contextual); sobre/fuera = hover (tooltips, botones de la barra de título,
    // menú de diseño); izq solo se observa para el panel de diseños (el toque de siempre ya va por la pantalla táctil).
    static final String EV_RATON = "(?:der,[0-9]{1,5},[0-9]{1,5},[01]|izq,[0-9]{1,5},[0-9]{1,5},[0-3]|sobre,[0-9]{1,5},[0-9]{1,5}|fuera)";
    static final java.util.regex.Pattern RATON = java.util.regex.Pattern.compile("raton " + EV_RATON + "(?:;" + EV_RATON + "){0,31}");   // compilada una vez: hasta 30 líneas por segundo
    static final Object cerrojoRaton = new Object();   // el lector de una sesión que muere y el de la nueva pueden coincidir un instante
    static boolean derPulsado, izqPulsado, hover; static long derT; static int rx, ry, sesionRaton;   // con cerrojoRaton; sesionRaton: la del Visor vigente
    static int arrastre = -1, ay; static boolean snapVisto;   // ventana cogida por la barra de título (taskId), y de su pulsación; panel de diseños mostrado
    static java.lang.reflect.Method botonAccion;   // MotionEvent.setActionButton (oculto): BUTTON_PRESS/RELEASE sin él se rechazan (sonda S9)
    static void raton(String l, int sesion) throws Exception {
        if (!RATON.matcher(l).matches()) return;
        Object di = dm.getClass().getMethod("getDisplayInfo", int.class).invoke(dm, 0);
        int w = di.getClass().getField("logicalWidth").getInt(di), h = di.getClass().getField("logicalHeight").getInt(di);   // girada, como manda el Visor
        float dp = di.getClass().getField("logicalDensityDpi").getInt(di) / 160f;
        synchronized (cerrojoRaton) {
            if (sesion != sesionRaton) return;   // de una sesión ya sustituida
            for (String ev : l.substring(6).split(";")) try {   // un evento que falla no se lleva los siguientes (un soltar)
                String[] c = ev.split(",");
                if (c[0].equals("fuera")) { salirHover(); continue; }
                int x = Integer.parseInt(c[1]), y = Integer.parseInt(c[2]);
                if (x >= w || y >= h) {   // fuera de la pantalla (p. ej. giró entre medias): ese evento no, salvo un soltar, que se lleva al borde
                    if (c.length < 4 || !(c[0].equals("der") ? c[3].equals("0") : c[3].matches("[23]"))) continue;
                    x = Math.min(x, w - 1); y = Math.min(y, h - 1);
                }
                if (c[0].equals("izq")) { snap(Integer.parseInt(c[3]), x, y, dp); izquierdo(Integer.parseInt(c[3]), x, y); continue; }
                if (c[0].equals("sobre")) { if (!derPulsado && !izqPulsado && escritorio) { rx = x; ry = y; mover(android.view.MotionEvent.ACTION_HOVER_MOVE, x, y, 0, 0); hover = true; } continue; }
                int S = android.view.MotionEvent.BUTTON_SECONDARY;
                if (c[3].equals("1")) {
                    if (izqPulsado) continue;   // derecho durante un arrastre con el izquierdo: se ignora (un solo puntero; su soltar no hará nada)
                    if (derPulsado) try { soltarDer(); } catch (Exception e) { Log.w(TAG, "raton: soltar el anterior " + e); }
                    if (izqPulsado) try { soltarIzq(); } catch (Exception e) { Log.w(TAG, "raton: soltar el izquierdo " + e); }   // un solo puntero: nunca dos DOWN seguidos   // se perdió su "soltar"; si no se deja, el DOWN nuevo lo sustituye (sigue "pulsado" si este también falla)
                    salirHover();   // como un ratón real: sin hover durante el clic
                    rx = x; ry = y; derT = android.os.SystemClock.uptimeMillis();
                    mover(android.view.MotionEvent.ACTION_DOWN, x, y, S, 0);
                    derPulsado = true;   // solo si el DOWN entró
                    mover(android.view.MotionEvent.ACTION_BUTTON_PRESS, x, y, S, S);
                } else if (derPulsado) { rx = x; ry = y; soltarDer(); }   // sin botón pulsado (el Visor descartó la pulsación), un "soltar" no hace nada
            } catch (Exception e) { Log.w(TAG, "raton " + ev + ": " + e); }
        }
    }
    /** Botón izquierdo del modo escritorio como ratón de Android (F7/plan/raton_izq_114.md): antes salía como dedo y los arrastres con
     *  ratón de la barra y de Inicio (isFromSource(SOURCE_MOUSE)) no llegaban con un ratón real. Con cerrojoRaton. */
    static void izquierdo(int fase, int x, int y) throws Exception {
        int P = android.view.MotionEvent.BUTTON_PRIMARY;
        if (fase == 0) {
            if (izqPulsado) try { soltarIzq(); } catch (Exception e) { Log.w(TAG, "raton: soltar el izquierdo anterior " + e); }   // se perdió su soltar
            if (derPulsado) try { soltarDer(); } catch (Exception e) { Log.w(TAG, "raton: soltar el derecho " + e); }
            salirHover();
            rx = x; ry = y; derT = android.os.SystemClock.uptimeMillis();
            mover(android.view.MotionEvent.ACTION_DOWN, x, y, P, 0);
            izqPulsado = true;   // solo si el DOWN entró
            mover(android.view.MotionEvent.ACTION_BUTTON_PRESS, x, y, P, P);
        } else if (izqPulsado) {   // sin pulsación (descartada o perdida), mover y soltar no hacen nada
            rx = x; ry = y;
            if (fase == 1) mover(android.view.MotionEvent.ACTION_MOVE, x, y, P, 0);
            else if (fase == 3) cancelarIzq();
            else { soltarIzq(); if (escritorio) { mover(android.view.MotionEvent.ACTION_HOVER_MOVE, x, y, 0, 0); hover = true; } }   // soltado y quieto: el hover vuelve sin esperar a moverlo
        }
    }
    static void cancelarIzq() throws Exception {   // interrupción (captura perdida, fin de sesión, a tableta): sin clic donde esté el puntero
        mover(android.view.MotionEvent.ACTION_CANCEL, rx, ry, android.view.MotionEvent.BUTTON_PRIMARY, 0);
        izqPulsado = false;
    }
    static void soltarIzq() throws Exception {   // como soltarDer: si el UP no entra, sigue pulsado y se reintenta
        try { mover(android.view.MotionEvent.ACTION_BUTTON_RELEASE, rx, ry, 0, android.view.MotionEvent.BUTTON_PRIMARY); } catch (Exception e) { Log.w(TAG, "raton: " + e); }
        mover(android.view.MotionEvent.ACTION_UP, rx, ry, 0, 0);
        izqPulsado = false;
    }
    static void soltarDer() throws Exception {   // si el UP no entra, sigue pulsado: el próximo soltar o el fin de sesión lo reintenta
        try { mover(android.view.MotionEvent.ACTION_BUTTON_RELEASE, rx, ry, 0, android.view.MotionEvent.BUTTON_SECONDARY); } catch (Exception e) { Log.w(TAG, "raton: " + e); }   // sin él, el UP suelta igual
        mover(android.view.MotionEvent.ACTION_UP, rx, ry, 0, 0);
        derPulsado = false;
    }
    /** Fin de sesión: nada pulsado, sin hover y sin panel de diseños a la vista. */
    static void soltarRaton() {
        synchronized (cerrojoRaton) {
            try { if (derPulsado) soltarDer(); } catch (Exception e) { Log.w(TAG, "raton: soltar " + e); }   // cada uno por su lado; lo que falle sigue marcado y se reintenta
            try { if (izqPulsado) cancelarIzq(); } catch (Exception e) { Log.w(TAG, "raton: cancelar el izquierdo " + e); }
            try { salirHover(); } catch (Exception e) { Log.w(TAG, "raton: hover " + e); }
            if (snapVisto) alLauncher("snap", "ocultar");
            arrastre = -1; snapVisto = false;
        }
    }
    /** Sesión nueva del Visor: suelta lo que dejó la anterior y, desde aquí, solo cuentan los "raton" de esta. */
    static int nuevaSesionRaton() { synchronized (cerrojoRaton) { soltarRaton(); return ++sesionRaton; } }
    static void salirHover() throws Exception { if (hover) { mover(android.view.MotionEvent.ACTION_HOVER_EXIT, rx, ry, 0, 0); hover = false; } }
    /** Un evento de ratón (puntero 0, SOURCE_MOUSE) por el mismo inyectar de la rueda; boton != 0 = actionButton de BUTTON_PRESS/RELEASE. */
    static void mover(int accion, int x, int y, int botones, int boton) throws Exception {
        android.view.MotionEvent.PointerProperties pp = new android.view.MotionEvent.PointerProperties();
        pp.toolType = android.view.MotionEvent.TOOL_TYPE_MOUSE; pp.id = 0;
        android.view.MotionEvent.PointerCoords pc = new android.view.MotionEvent.PointerCoords();
        pc.x = x; pc.y = y;
        long t = android.os.SystemClock.uptimeMillis();
        boolean pulsado = accion == android.view.MotionEvent.ACTION_DOWN || accion == android.view.MotionEvent.ACTION_UP || boton != 0 || botones != 0;   // MOVE con botón: mismo downTime que su DOWN
        android.view.MotionEvent e = android.view.MotionEvent.obtain(pulsado ? derT : t, t, accion, 1, new android.view.MotionEvent.PointerProperties[]{pp},
                new android.view.MotionEvent.PointerCoords[]{pc}, 0, botones, 1, 1, 0, 0, android.view.InputDevice.SOURCE_MOUSE, 0);
        try {
            if (boton != 0) { if (botonAccion == null) botonAccion = android.view.MotionEvent.class.getMethod("setActionButton", int.class); botonAccion.invoke(e, boton); }
            if (!inyectar(e)) throw new IOException("rechazado " + android.view.MotionEvent.actionToString(accion));   // quien llama no da el estado por cambiado
        } finally { e.recycle(); }
    }
    // Arrastre de una ventana por su barra de título (diseño §6): al subir cerca del borde de arriba, el launcher pinta el panel de diseños
    // (OrdenPanel "snap": mostrar,<taskId> | mover,x,y | soltar,x,y | ocultar) y, al soltar sobre una zona, pide "colocar". fase 0/1/2.
    static void snap(int fase, int x, int y, float dp) {
        try {
            boolean vivo = (fase == 1 || fase == 2) && arrastre > 0 && escritorio;   // 3 (cancelado): se va, como al soltar fuera
            if (snapVisto && (!vivo || fase == 1 && y > 200 * dp)) { snapVisto = false; alLauncher("snap", "ocultar"); }   // cancelado o de vuelta abajo: como Windows, se va
            else if (vivo && snapVisto) alLauncher("snap", (fase == 2 ? "soltar," : "mover,") + x + "," + y);
            else if (vivo && fase == 1 && y < Math.min(64 * dp, ay - 8 * dp)) { snapVisto = true; alLauncher("snap", "mostrar," + arrastre); alLauncher("snap", "mover," + x + "," + y); }
            if (fase != 1) { arrastre = -1; snapVisto = false; }
            if (fase == 0 && escritorio) for (Object t : vivas()) {   // de arriba abajo: la primera ventana (libre o PiP) bajo el punto es la cogida
                Object wc = configVentana(t); int modo = entero(wc, "getWindowingMode");
                if (modo != 5 && modo != 2 || !t.getClass().getField("isVisible").getBoolean(t)) continue;   // el fondo de la desk y el inicio, a pantalla completa, no tapan
                android.graphics.Rect b = (android.graphics.Rect) wc.getClass().getMethod("getBounds").invoke(wc);
                if (!b.contains(x, y)) continue;
                if (enDesk(t) && y < b.top + 40 * dp) { arrastre = t.getClass().getField("taskId").getInt(t); ay = y; }   // por la barra de título de AOSP (40 dp)
                break;
            }
        } catch (Exception e) { Log.w(TAG, "snap: " + e); }
    }

    /** Pulsa y suelta una tecla inyectándola en el sistema desde este proceso root (sin arrancar "input": instantáneo). */
    static boolean tecla(int codigo) {
        try {
            long t = android.os.SystemClock.uptimeMillis();
            for (int a : new int[]{android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.ACTION_UP}) {
                android.view.KeyEvent k = new android.view.KeyEvent(t, t, a, codigo, 0, 0, android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0,
                        android.view.InputDevice.SOURCE_KEYBOARD);
                if (!inyectar(k)) return false;
            }
            return true;
        } catch (Throwable e) { Log.w(TAG, "tecla " + codigo + ": " + e); return false; }
    }

    // Ajustes rápidos del launcher que una app normal no puede mover. Wi-Fi y Bluetooth son los de Windows (la base):
    // el toque del usuario se le manda tal cual (cmd wifi queda como com.android.shell y wifiLlamador no lo reenviaría).
    static void ajuste(String que, String v) throws Exception {
        boolean on = v.equals("on");
        if (que.equals("wifi")) {
            if (!v.equals(wifiEstado())) sh("cmd wifi set-wifi-enabled " + (on ? "enabled" : "disabled"));
            synchronized (cerrojo) { if (!v.equals(wifiWindows)) { wifiWindows = v; encolar("wifi", v); } }
        } else if (que.equals("bt")) {
            synchronized (cerrojo) { btWindows = v; encolar("bt", v); }
        } else if (que.equals("avion")) {
            sh("cmd connectivity airplane-mode " + (on ? "enable" : "disable"));
        } else {
            sh("cmd power set-mode " + (on ? 1 : 0));   // ahorro de batería
            // Android -> Windows (punto 8). shortcut: solo desde estos ajustes rápidos; el de la app Ajustes no avisa (sin
            // proceso de app, AMS rechaza el receptor y ContentService el observador: medido 17/11). Mejora: avisar desde el launcher.
            synchronized (cerrojo) { if (!v.equals(ahorroWindows)) { ahorroWindows = v; encolar("ahorro", v); } }
        }
        Log.i(TAG, "ajuste " + que + " " + v);
    }

    // Modo lectura (ESTADO 116, F7/plan/lectura_diseno.md). El estado previo se escribe ANTES de aplicar; al quitarlo, o al
    // arrancar el agente si murió con el modo puesto, se restaura, se comprueba y solo entonces se borra (si no, se reintenta).
    // Wi-Fi no se toca: Mihon baja las páginas.
    static final String LECTURA = "/data/local/tmp/surfacedual_lectura";
    static final Object cerrojoLectura = new Object();
    // Una línea por valor: peak_refresh_rate, 3 escalas de animación, low_power, ubicación, Mihon y launcher ya exentos de Doze, Doze forzado.
    static final String LEER_LECTURA = "settings get system peak_refresh_rate; for k in window_animation_scale transition_animation_scale animator_duration_scale low_power; "
            + "do settings get global $k; done; cmd location is-location-enabled; w=$(cmd deviceidle whitelist); "
            + "for p in app.mihon com.surfacedual.launcher; do case \"$w\" in *,$p,*) echo si;; *) echo no;; esac; done; dumpsys deviceidle | grep -c mForceIdle=true";
    static final String NUM = "null|[0-9]{1,3}(\\.[0-9]{1,6})?";
    static final String[] PATRON = {NUM, NUM, NUM, NUM, "null|[01]", "true|false", "si|no", "si|no", "[01]"};
    static final String[] DEFECTO = {"null", "null", "null", "null", "0", "true", "si", "si", "0"};   // valor dañado: el de fábrica, sin quitar exenciones

    static boolean lectura() { return new java.io.File(LECTURA).exists(); }

    static String[] leerLectura() throws Exception {
        String[] v = sh(LEER_LECTURA).trim().split("\n");
        if (v.length != PATRON.length) throw new IOException("lectura: estado ilegible: " + String.join("|", v));
        for (int i = 0; i < v.length; i++) v[i] = v[i].trim();
        return v;
    }

    static void lectura(boolean on) throws Exception {
        synchronized (cerrojoLectura) {
            java.nio.file.Path f = java.nio.file.Paths.get(LECTURA);
            if (on) {
                if (!lectura()) {
                    // /data/local/tmp lo escribe shell: CREATE_NEW no sigue un enlace puesto ahí. Sin renombrar: la política SELinux del
                    // agente no da "rename" (medido 18/11); son ~40 bytes de una escritura y un archivo a medias se lee con valores de fábrica.
                    java.nio.file.Files.write(f, (String.join("\n", leerLectura()) + "\n").getBytes(StandardCharsets.US_ASCII), java.nio.file.StandardOpenOption.CREATE_NEW);
                }
                // 60 Hz: SurfaceFlinger pinta la mitad en cada cambio de página (medido 18/11: 183 cuadros contra 348 en 3 s).
                // Doze forzado con la pantalla encendida: apps de fondo sin red, trabajos (la sincronización incluida) ni alarmas;
                // el lector en primer plano no se toca. Exentos: Mihon (descargas) y el launcher (el visor le habla por TCP).
                try {   // si algo falla a medias, se deshace lo puesto (el respaldo ya está escrito)
                sh("settings put system peak_refresh_rate 60; for k in window_animation_scale transition_animation_scale animator_duration_scale; do settings put global $k 0; done; "
                        + "cmd location set-location-enabled false; cmd deviceidle whitelist +app.mihon +com.surfacedual.launcher; dumpsys deviceidle force-idle");
                ajuste("ahorro", "on");   // ahorro de Android y de Windows (Windows lo restaura solo al ocultar Android)
                // El botón dice la verdad: si algo no quedó puesto, se deshace todo y el launcher recibe el fallo.
                String[] a = leerLectura();
                if (!(a[0].equals("60") && a[1].equals("0") && a[2].equals("0") && a[3].equals("0") && a[5].equals("false") && a[8].equals("1"))) {
                    lectura(false);
                    throw new IOException("lectura: no se aplicó (" + String.join("|", a) + ")");
                }
                } catch (Exception x) { if (lectura()) try { lectura(false); } catch (Exception y) { Log.w(TAG, "lectura: deshacer", y); } throw x; }
                synchronized (cerrojo) { encolar("lectura", "on"); }
            } else if (lectura()) {
                // Archivo que shell puede cambiar: solo uno normal y pequeño (sin enlace); si no, valores de fábrica. Cada valor, validado.
                boolean sano = java.nio.file.Files.isRegularFile(f, java.nio.file.LinkOption.NOFOLLOW_LINKS) && java.nio.file.Files.size(f) < 512;
                String[] v = sano ? new String(java.nio.file.Files.readAllBytes(f), StandardCharsets.US_ASCII).split("\n") : new String[0];
                String[] e = new String[PATRON.length];
                for (int i = 0; i < e.length; i++) e[i] = i < v.length && v[i].trim().matches(PATRON[i]) ? v[i].trim() : DEFECTO[i];
                String[] k = {"system peak_refresh_rate", "global window_animation_scale", "global transition_animation_scale", "global animator_duration_scale"};
                StringBuilder o = new StringBuilder((e[8].equals("0") ? "dumpsys deviceidle unforce" : "true") + "; cmd location set-location-enabled " + e[5]);
                for (int i = 0; i < k.length; i++) o.append(e[i].equals("null") ? "; settings delete " + k[i] : "; settings put " + k[i] + " " + e[i]);
                if (e[6].equals("no")) o.append("; cmd deviceidle whitelist -app.mihon");
                if (e[7].equals("no")) o.append("; cmd deviceidle whitelist -com.surfacedual.launcher");
                sh(o.toString());
                ajuste("ahorro", e[4].equals("1") ? "on" : "off");
                String[] ahora = leerLectura();   // el ahorro no se compara: con cargador Android lo ignora (medido 18/11)
                for (int i : new int[]{0, 1, 2, 3, 5, 6, 7, 8})
                    if (!ahora[i].equals(e[i])) throw new IOException("lectura: el valor " + i + " no volvió (" + ahora[i] + " en vez de " + e[i] + ")");
                java.nio.file.Files.delete(f);
            }
            if (!on) synchronized (cerrojo) { encolar("lectura", "off"); }   // también si no había archivo: el visor vuelve a lo normal
        }
        Log.i(TAG, "lectura " + (on ? "on" : "off"));
    }

    static Object atm() throws Exception { return Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null); }

    static java.util.List<?> recientes(Object atm) throws Exception {
        Object lista = atm.getClass().getMethod("getRecentTasks", int.class, int.class, int.class).invoke(atm, 100, 0, 0);
        return (java.util.List<?>) lista.getClass().getMethod("getList").invoke(lista);
    }

    static String paquete(Object o) {
        android.app.ActivityManager.RecentTaskInfo t = (android.app.ActivityManager.RecentTaskInfo) o;
        android.content.ComponentName c = t.baseIntent == null ? null : t.baseIntent.getComponent();
        if (c == null) c = t.baseActivity;   // intent sin componente: la actividad raíz de la tarea
        return c == null ? null : c.getPackageName();
    }

    // Selector de apps (tres dedos a los lados, como Windows 11): SELECTOR con fase empezar/mover/soltar/cancelar y pasos (acumulado, + = dedos a la
    // derecha). El visor funde dos órdenes seguidas de la misma clave: si falta "empezar", o el último "mover" antes de soltar (el launcher abre lo
    // marcado con el último mover), se pone aquí. Receptor: OrdenPanel del launcher (manifiesto, protegido con DUMP; F7/plan/selector_apps.md).
    static boolean selectorAbierto; static int selectorPasos;   // solo el hilo de ORDENES
    static void selector(String v) {
        int k = v.indexOf(','); String fase = v.substring(0, k); int pasos = Integer.parseInt(v.substring(k + 1));
        boolean fin = fase.equals("soltar") || fase.equals("cancelar");
        if (!selectorAbierto && fase.equals("cancelar")) return;
        if (!selectorAbierto && !fase.equals("empezar")) aSelector("empezar", 0);
        if (fase.equals("soltar") && pasos != selectorPasos) aSelector("mover", pasos);
        selectorAbierto = !fin;
        aSelector(fase, pasos);
    }
    static void aSelector(String fase, int pasos) {
        selectorPasos = fase.equals("empezar") ? 0 : pasos;
        if (difundir(new android.content.Intent("com.surfacedual.launcher.SELECTOR").setClassName("com.surfacedual.launcher", "com.surfacedual.launcher.OrdenPanel").putExtra("fase", fase).putExtra("pasos", pasos), "selector")) return;
        try { sh("cmd activity broadcast --receiver-foreground -a com.surfacedual.launcher.SELECTOR -n com.surfacedual.launcher/.OrdenPanel --es fase " + fase + " --ei pasos " + pasos); } catch (Exception e) { Log.w(TAG, "selector: " + e); }   // valores validados
    }

    // Recientes propios del launcher (0.e): "tarea:paquete,..." de la más reciente a la más vieja, una por app.
    // enfocada: ":1" tras la tarea enfocada (la Barra del modo escritorio la marca; minis no la quiere).
    static String tareas(boolean enfocada) throws Exception {
        Object atm = atm();
        StringBuilder r = new StringBuilder();
        java.util.HashSet<String> vistas = new java.util.HashSet<>();
        for (Object o : recientes(atm)) {
            String pkg = paquete(o);
            if (pkg == null || pkg.equals("com.surfacedual.launcher") || !vistas.add(pkg)) continue;
            int id = ((android.app.ActivityManager.RecentTaskInfo) o).taskId;
            r.append(r.length() == 0 ? "" : ",").append(id).append(':').append(pkg);
            if (enfocada && o.getClass().getField("isFocused").getBoolean(o)) r.append(":1");
            if (vistas.size() == 12) break;
        }
        return r.toString();
    }

    // "minis": las miniaturas de esas tareas, aparte de "tareas" para que las tarjetas salgan al instante (17/11).
    // Un solo plazo de 4 s para todo el lote: la cola del launcher (traer, cerrar, asa...) no espera más aunque el ayudante
    // se cuelgue (revisión Kimi/Gemini 17/11: antes hasta 3 s por tarea, 36 s con 12).
    static String minis(String lista, java.util.List<String> tiene) {
        long hasta = android.os.SystemClock.uptimeMillis() + 4000;
        StringBuilder r = new StringBuilder();
        for (String t : lista.split(",")) {
            int k = t.indexOf(':');
            long queda = hasta - android.os.SystemClock.uptimeMillis();
            if (k <= 0) continue;
            if (queda <= 0) break;
            String pkg = t.substring(k + 1);
            try {
                String b = miniatura(Integer.parseInt(t.substring(0, k)), pkg, tiene.contains(pkg), queda);
                if (b != null) r.append(' ').append(pkg).append(':').append(b);
            } catch (Exception e) { Log.w(TAG, "miniatura " + pkg + ": " + e); }
        }
        return r.toString();
    }

    // La imagen la hace el ayudante (uid shell): HWUI en el proceso root no arranca (Choreographer, EPERM de binder) y
    // abortaba el agente (17/11). Va al launcher por el socket; él la guarda en sus archivos.
    static final java.util.Map<String, Long> capturasEnviadas = new java.util.concurrent.ConcurrentHashMap<>();
    static final java.util.Map<Integer, java.util.concurrent.CompletableFuture<String[]>> minis = new java.util.concurrent.ConcurrentHashMap<>();
    static String miniatura(int id, String pkg, boolean laTiene, long msMax) throws Exception {
        // Misma captura que la última enviada y el launcher aún la tiene: nada (revisión 16/11: antes 12 JPEG en cada apertura).
        long conocida = laTiene ? capturasEnviadas.getOrDefault(pkg, 0L) : 0;
        java.util.concurrent.CompletableFuture<String[]> f = new java.util.concurrent.CompletableFuture<>();
        minis.put(id, f);
        String[] r;
        try { alAyudante("mini " + id + " " + conocida); r = f.get(Math.min(3000, msMax), java.util.concurrent.TimeUnit.MILLISECONDS); }   // "mini id hora jpeg|=|-"
        finally { minis.remove(id); }
        if (r[3].equals("-") || r[3].equals("=")) return null;
        capturasEnviadas.put(pkg, Long.parseLong(r[2]));
        return r[3];
    }

    // En el ayudante. La última imagen que guardó WindowManager de la tarea; la de delante aún no tiene: se toma ahora (medido 17/11).
    static String capturar(int id, long conocida) throws Exception {
        // Android 17: ITaskSnapshotManager.getTaskSnapshot(tarea, capturada después de (0 = cualquiera), resolución: 1 alta,
        // 2 baja (la mitad), 3 cualquiera; 0 lanza excepción). getHardwareBuffer() devuelve null fuera de system_server: mSnapshot.
        Object sm = atm().getClass().getMethod("getTaskSnapshotManager").invoke(atm());
        // 3 = cualquiera: las tareas de antes de reiniciar solo tienen la guardada en disco (con 2 no salía nada: Play Store, 17/11)
        Object s = sm.getClass().getMethod("getTaskSnapshot", int.class, long.class, int.class).invoke(sm, id, 0L, 3);
        if (s == null) s = sm.getClass().getMethod("takeTaskSnapshot", int.class, boolean.class, boolean.class, boolean.class).invoke(sm, id, false, false, false);
        if (s == null) return "0 -";
        long hora = 0;
        try { java.lang.reflect.Field fh = s.getClass().getDeclaredField("mCaptureTime"); fh.setAccessible(true); hora = fh.getLong(s); }
        catch (Exception e) { }
        if (hora != 0 && hora == conocida) return hora + " =";
        java.lang.reflect.Field f = s.getClass().getDeclaredField("mSnapshot");
        f.setAccessible(true);
        android.hardware.HardwareBuffer hb = (android.hardware.HardwareBuffer) f.get(s);
        android.graphics.Bitmap b = null, sw = null, chica = null;
        try {   // todo se libera aunque falle a medias (revisión Kimi 17/11: memoria nativa del ayudante)
            b = hb == null ? null : android.graphics.Bitmap.wrapHardwareBuffer(hb, null);
            if (b == null) return "0 -";
            sw = b.copy(android.graphics.Bitmap.Config.ARGB_8888, false);
            chica = android.graphics.Bitmap.createScaledBitmap(sw, 864, 864 * sw.getHeight() / sw.getWidth(), true);   // ~ancho de la tarjeta
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            chica.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, o);
            return hora + " " + java.util.Base64.getEncoder().encodeToString(o.toByteArray());
        } finally {
            if (chica != null && chica != sw) chica.recycle();
            if (sw != null) sw.recycle();
            if (b != null) b.recycle();
            if (hb != null) hb.close();
        }
    }

    // Quita de Recientes todas las tareas de la app ("*": todas menos el launcher).
    static void cerrar(String pkg) throws Exception {
        Object atm = atm();
        java.lang.reflect.Method quitar = atm.getClass().getMethod("removeTask", int.class);
        for (Object o : recientes(atm)) {
            String p = paquete(o);
            if (p == null || p.equals("com.surfacedual.launcher") || !(pkg.equals("*") || pkg.equals(p))) continue;
            quitar.invoke(atm, ((android.app.ActivityManager.RecentTaskInfo) o).taskId);
        }
        Log.i(TAG, "cerrar " + pkg);
    }

    // Una tarjeta por app (0.b) y sin el trampolín de Archivos, que crea otra tarea y se ve negro (0.a, medido 16/11): si la
    // app ya tiene tarea (la más reciente primero), se trae al frente como desde Recientes.
    // Las demás tareas de la app se quitan de Recientes (pedido 16/11: una tarjeta por app); sin tarea viva se quitan todas
    // las muertas y el launcher abre una nueva.
    static boolean traer(String pkg) throws Exception {
        Object atm = atm();
        java.lang.reflect.Method quitar = atm.getClass().getMethod("removeTask", int.class);
        int elegida = -1;
        for (Object o : recientes(atm)) {
            android.app.ActivityManager.RecentTaskInfo t = (android.app.ActivityManager.RecentTaskInfo) o;
            if (!pkg.equals(paquete(o))) continue;
            // solo tareas vivas: las de antes de reiniciar (Archivos) "se abren" con éxito pero la app las cierra sola (medido 16/11)
            if (elegida < 0 && t.isRunning) elegida = t.taskId;
            else quitar.invoke(atm, t.taskId);
        }
        if (elegida < 0) return false;
        int r = (int) atm.getClass().getMethod("startActivityFromRecents", int.class, android.os.Bundle.class).invoke(atm, elegida, null);
        Log.i(TAG, "traer " + pkg + " tarea " + elegida + " -> " + r);
        return r >= 0;
    }

    // Solo con órdenes armadas aquí (valores validados antes). Salida a un archivo (un tubo lleno colgaría al hijo) y
    // tope de 15 s: un am/dumpsys atascado no bloquea al agente.
    static String sh(String orden) throws Exception { return sh(orden, 15); }
    static String sh(String orden, int segundos) throws Exception {
        java.io.File salida = java.io.File.createTempFile("agente", ".txt", new java.io.File("/data/local/tmp"));
        try {
            Process p = new ProcessBuilder("/system/bin/sh", "-c", orden).redirectErrorStream(true).redirectOutput(salida).start();
            if (!p.waitFor(segundos, java.util.concurrent.TimeUnit.SECONDS)) { p.destroyForcibly(); throw new IOException("sin respuesta en " + segundos + " s: " + orden.split(" ")[0]); }
            return new String(java.nio.file.Files.readAllBytes(salida.toPath()), StandardCharsets.UTF_8);
        } finally { salida.delete(); }
    }

    interface Aviso { void en(Parcel datos); }

    // Oyente binder sin la clase Stub oculta: atiende la transacción 1 (el único método de estos AIDL oneway).
    static Object oyente(String interfaz, Aviso a) throws Exception {
        return Class.forName(interfaz + "$Stub").getMethod("asInterface", IBinder.class).invoke(null, new Binder() {
            @Override protected boolean onTransact(int c, Parcel d, Parcel r, int f) {
                if (c == 1) { d.enforceInterface(interfaz); a.en(d); }
                return true;
            }
        });
    }

    static Object servicio(String nombre, String interfaz) throws Exception {
        Object b = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, nombre);
        return Class.forName(interfaz + "$Stub").getMethod("asInterface", IBinder.class).invoke(null, b);
    }
}
