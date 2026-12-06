package com.surfacedual.launcher;

import android.animation.LayoutTransition;
import android.app.ActivityOptions;
import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.PlaybackState;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;
import android.text.format.DateUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import android.view.animation.PathInterpolator;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextClock;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Paneles de tablet con esencia Windows 11 (F7/plan/interfaz_a.md y _b.md, fotos F7/referencia_tab): ajustes rápidos
 * (arriba a la derecha), notificaciones (arriba a la izquierda), multitarea y cajón de apps. Ventanas superpuestas como
 * la Isla: salen encima de cualquier app sin cambiar de actividad. El cajón vive en el inicio (Inicio.abrirCajon). Fluent: acrílico oscuro, radios 16–28 dp, acento
 * #60CDFF, Selawik, entrada 200 ms con curva de desaceleración y salida 140 ms. Sin animaciones continuas.
 */
class Paneles {
    static final String TAG = "paneles";
    static final int TEXTO2 = Inicio.TEXTO2, TEXTO3 = 0x8AFFFFFF, SUPERFICIE = 0x12FFFFFF,
            BORDE = 0x1FFFFFFF, APAGADO = 0x1FFFFFFF;
    static Paneles yo;
    static String ultimasTareas = "";                        // "tarea:paquete,..." (la última respuesta del agente)
    static final Map<String, Bitmap> miniaturas = new HashMap<>();
    static final Map<String, Long> fechas = new HashMap<>();   // fecha del archivo de cada miniatura ya decodificada
    static final java.util.concurrent.ExecutorService decodificador = java.util.concurrent.Executors.newSingleThreadExecutor();

    static Paneles de(Context c) {
        Tema.cargar(c.getApplicationContext());
        if (yo == null) yo = new Paneles(c.getApplicationContext());
        return yo;
    }

    final Context ctx;
    final WindowManager wm;
    final Handler principal = new Handler(Looper.getMainLooper());
    final PathInterpolator entrada = Fluent.ENTRADA, salida = Fluent.SALIDA;
    FrameLayout raiz;
    View saliendo;           // la ventana que se está cerrando (se quita ya si se abre otra)
    String abierto;
    View tarjeta;            // lo que se desplaza al salir
    float salidaY;
    LinearLayout listaNoti, rejillaTareas;
    String pintado;          // la lista de tareas que ya está dibujada (no se rehacen las tarjetas si no cambió)

    /**
     * Una ventana por panel, hecha una vez (al arrancar el inicio) y que queda puesta pero invisible: abrir solo refresca
     * los datos, la hace visible y repite las animaciones de entrada. Antes cada apertura creaba la ventana (superficie
     * nueva de 2880x1920) y todas las vistas: "Slow UI thread" y tirones al abrir (medido 17/11).
     */
    static class Hecho {
        FrameLayout raiz; View tarjeta; float salidaY; LinearLayout listaNoti, rejillaTareas;
        final List<Runnable> alAbrir = new ArrayList<>();
        Runnable refrescar;
    }
    final Map<String, Hecho> hechos = new HashMap<>();
    Hecho armando;   // el que se está construyendo: entrar() y velo() le apuntan sus animaciones de entrada
    String clave;    // tamaño de pantalla y dock con que se hicieron (Inicio.mostrar)

    /** Deja hechas las tres ventanas sin mostrarlas (llamado desde el inicio, ya dibujado). */
    void precalentar() {
        for (String c : new String[] { "qs", "noti", "recientes", "selector" }) if (Settings.canDrawOverlays(ctx)) hecho(c);
        if (Barra.activa && Settings.canDrawOverlays(ctx)) hecho("calendario");   // solo existe con la barra (modo escritorio)
    }

    /** Al girar o cambiar el dock: se rehacen la próxima vez. */
    void olvidar() {
        if (raiz != null) cerrar();
        for (Hecho h : hechos.values()) quitar(h.raiz);
        hechos.clear();
        pintado = null;
        tarjetasApps = null;   // no retiene la ventana de apps quitada
    }

    Paneles(Context c) {
        ctx = new ContextThemeWrapper(c, android.R.style.Theme_DeviceDefault);
        wm = ctx.getSystemService(WindowManager.class);
        Inicio.fuentes(c);
        assert paquetes("39:com.a.b,7:c.d").equals(Arrays.asList("com.a.b", "c.d")) && paquetes("").isEmpty() && paquetes(" ").isEmpty();
        assert redDe("wifi 4d6920c3b1 80 gs")[0].equals("Mi ñ") && redDe("wifi 4d6 80 gs") == null && redDe("wifi 4d 80 xs") == null && redDe("wifi  80 gs") == null && redDe("wifi 4d 101 gs") == null;
    }

    // ---------- abrir y cerrar ----------

    // ---------- cortina: bajar desde arriba siguiendo el dedo ----------

    static final Handler HILO = new Handler(Looper.getMainLooper());
    boolean siguiendo;   // la tarjeta va con el dedo (entre el primer "tiron" y el soltar)
    int dyCortina;       // lo último que bajó el dedo

    /** Del visor por 4445: "tiron noti|qs <px bajados> [<px/s al soltar>]". Validado aquí: viene de la red. */
    static void delVisor(Context c, String l) {
        if (!l.matches("tiron (noti|qs) -?[0-9]{1,5}( -?[0-9]{1,6})?")) return;
        String[] p = l.split(" ");
        HILO.post(() -> {
            Paneles yo = de(c); boolean suelta = p.length == 4;
            yo.tiron(p[1], Integer.parseInt(p[2]), suelta, suelta ? Integer.parseInt(p[3]) : 0);
            HILO.removeCallbacks(yo.caducar);
            if (!suelta) HILO.postDelayed(yo.caducar, 1000);   // solo el visor: su soltar puede perderse (el del inicio no)
        });
    }

    // Sin noticias del dedo en 1 s (visor cerrado o reconectado, línea perdida): se suelta donde esté, nunca queda a medias.
    final Runnable caducar = () -> { if (siguiendo && abierto != null) tiron(abierto, dyCortina, true, 0); };

    /**
     * Como la cortina de Android (pedido 18/11): la tarjeta sale de arriba y su borde de abajo va con el dedo (1:1); al
     * soltar termina de abrirse si bajó un tercio o se lanzó hacia abajo, y si no vuelve a subir.
     */
    void tiron(String cual, int dy, boolean suelta, int vel) {
        if (!siguiendo) {
            // ya abierto (bajar otra vez no hace nada; cerrar es tocar fuera) o soltar sin arrastre en curso
            if (cual.equals(abierto) || suelta) return;
            alternar(cual);
            if (!cual.equals(abierto) || tarjeta == null) return;
            siguiendo = true;
            tarjeta.animate().cancel(); Fluent.parar(tarjeta);
            tarjeta.setAlpha(1f); tarjeta.setScaleX(1f); tarjeta.setScaleY(1f);
            // refrescar() pudo cambiar su alto: tras medirla se recoloca aunque el dedo esté quieto
            View tj = tarjeta;
            tj.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
                @Override public boolean onPreDraw() {   // ya medida: antes del primer cuadro visible
                    tj.getViewTreeObserver().removeOnPreDrawListener(this);
                    if (siguiendo && tj == tarjeta) tiron(cual, dyCortina, false, 0);
                    return true;
                }
            });
        }
        View t = tarjeta;
        if (t == null || !cual.equals(abierto)) { siguiendo = false; return; }
        dyCortina = dy;
        float oculto = -Math.max(t.getBottom(), dp(200));   // fuera de la pantalla por arriba (sin medir aún: 200 dp)
        float y = Math.min(0f, oculto + dy);
        if (!suelta) { t.setTranslationY(y); return; }
        siguiendo = false;
        if (vel > 800 || vel > -300 && y > oculto * 2 / 3) {
            Fluent.muelle(t, View.TRANSLATION_Y, 0f, Math.max(0, vel), 1f, Fluent.OMEGA_DEDO, null);   // sigue con la velocidad del dedo y se asienta (interrumpible)
        } else {
            t.animate().cancel(); Fluent.parar(t); t.setTranslationY(y);
            salidaY = oculto;   // cerrar() la sube del todo mientras se funde
            cerrar();
        }
    }

    void alternar(String cual) {
        siguiendo = false; HILO.removeCallbacks(caducar);   // la caducidad de un arrastre anterior no toca a este
        long pedido = SystemClock.uptimeMillis();
        if (cual.equals(abierto)) { cerrar(); return; }
        if (cual.equals("cajon")) {
            // El cajón es parte del inicio (así una app se arrastra del cajón al inicio): se trae el inicio con el cajón abierto.
            if (raiz != null) cerrar();
            { Inicio.panelPedido = "cajon"; ctx.startActivity(new Intent(ctx, Inicio.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
            return;
        }
        if ((cual.equals("recientes") || cual.equals("apps")) && Inicio.instancia == null) {
            // shortcut: sin el inicio vivo no hay lista de apps ni dock; se abre el inicio y él pide el panel (Inicio.panelDe).
            // Si se nota, cargar aquí las apps.
            { Inicio.panelPedido = cual; ctx.startActivity(new Intent(ctx, Inicio.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
            return;
        }
        if (Inicio.instancia != null) Inicio.instancia.asentar();   // páginas o Discover a medio deslizar: a su sitio
        if (raiz != null) ocultar(raiz);   // otro panel abierto: el nuevo lo sustituye sin esperar su salida
        if (saliendo != null) ocultar(saliendo);   // reabierto antes de 140 ms
        saliendo = null;
        raiz = null; abierto = null; listaNoti = null; rejillaTareas = null;
        if (!Settings.canDrawOverlays(ctx)) return;
        Hecho h = hecho(cual);
        if (h == null) return;
        abierto = cual; raiz = h.raiz; tarjeta = h.tarjeta; salidaY = h.salidaY; listaNoti = h.listaNoti; rejillaTareas = h.rejillaTareas;
        islaRepasa();
        if (h.refrescar != null) h.refrescar.run();
        for (Runnable a : h.alAbrir) a.run();
        FrameLayout r = raiz;
        r.animate().cancel();
        r.setAlpha(1f);
        mostrar(r, true);
        r.requestFocus();
        r.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                r.getViewTreeObserver().removeOnPreDrawListener(this);
                Log.i(TAG, cual + " dibujado a los " + (SystemClock.uptimeMillis() - pedido) + " ms de la orden");
                return true;
            }
        });
    }

    /** La ventana del panel: la ya hecha o, la primera vez, una nueva (puesta e invisible). */
    Hecho hecho(String cual) {
        Hecho h = hechos.get(cual);
        if (h != null) return h;
        h = armando = new Hecho();
        FrameLayout r = raiz = new FrameLayout(ctx) {
            @Override public boolean dispatchKeyEvent(KeyEvent e) {
                if (e.getKeyCode() == KeyEvent.KEYCODE_BACK || e.getKeyCode() == KeyEvent.KEYCODE_ESCAPE) {
                    if (e.getAction() == KeyEvent.ACTION_UP) cerrar();
                    return true;
                }
                return super.dispatchKeyEvent(e);
            }
            @Override public boolean onTouchEvent(MotionEvent e) {   // toque fuera de las tarjetas (ellas son pulsables)
                if (e.getActionMasked() == MotionEvent.ACTION_UP) cerrar();
                return true;
            }
            // El fundido de salida se aplica a cada hijo: sin capa intermedia de 2880x1920 (la GPU virtual va justa, 17/11).
            @Override public boolean hasOverlappingRendering() { return false; }
        };
        r.setFocusableInTouchMode(true);
        if (cual.equals("qs")) armarQs();
        else if (cual.equals("noti")) armarNoti(Gravity.TOP | Gravity.START, .62f);
        else if (cual.equals("calendario")) armarCalendario();
        else if (cual.equals("apps")) armarApps();
        else if (cual.equals("selector")) armarSelector();
        else armarRecientes();
        // Pantalla completa también para ajustes y avisos: el toque de fuera cierra y no llega a la app de debajo (como la
        // cortina de Android).
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        p.setFitInsetsTypes(0);   // de borde a borde: la barra de estado queda encima, transparente
        p.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        p.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING;   // el buscador está arriba: el teclado no lo tapa
        p.setTitle("SurfaceDual " + cual);
        h.raiz = r; h.tarjeta = tarjeta; h.salidaY = salidaY; h.listaNoti = listaNoti; h.rejillaTareas = rejillaTareas;
        armando = null; raiz = null; tarjeta = null; listaNoti = null; rejillaTareas = null;
        // Nace oculta (ver mostrar): con superficie y alfa 0 (por omisión) o, con panel_vivo=0, INVISIBLE sin superficie.
        if (VIVO) { p.alpha = 0f; p.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE; }
        else r.setVisibility(View.INVISIBLE);
        Barra.sinOcultar(p);   // visibles con Ajustes de Android delante, como la barra (F7/plan/escritorio_112_tandaBE.md)
        try { wm.addView(r, p); } catch (RuntimeException e) { Log.w(TAG, "sin ventana", e); return null; }
        hechos.put(cual, h);
        if (Barra.yo != null) Barra.yo.alFrente();   // la barra sigue encima de los paneles (su velo no la tapa, como en Windows)
        return h;
    }

    void cerrar() {
        FrameLayout r = raiz;
        if (r == null) return;
        raiz = null; abierto = null; listaNoti = null; rejillaTareas = null; siguiendo = false; HILO.removeCallbacks(caducar);
        saliendo = r;
        islaRepasa();
        r.animate().cancel();
        r.animate().alpha(0f).setDuration(Fluent.RAPIDO).setInterpolator(salida).withEndAction(() -> {
            ocultar(r);
            if (saliendo == r) saliendo = null;
        });
        if (tarjeta != null) Fluent.parar(tarjeta);
        if (tarjeta != null) tarjeta.animate().translationY(salidaY).scaleX(.97f).scaleY(.97f).setDuration(Fluent.RAPIDO).setInterpolator(salida);
        tarjeta = null;
    }

    /** Con un panel abierto la isla se esconde (y el visor deja de tomar sus toques), como bajo la cortina de Android. */
    void islaRepasa() { IslaOyente o = IslaOyente.activo; if (o != null && o.isla != null) o.isla.aplicarVisibilidad(); }

    void ocultar(View r) {
        r.animate().cancel();
        mostrar(r, false);
        r.setAlpha(1f);
    }

    /**
     * Muestra u oculta la ventana de un panel SIN soltar su superficie: oculta = alfa de ventana 0 (SurfaceFlinger no la
     * compone), sin toques ni foco. Con View.INVISIBLE Android destruía la superficie y el primer cuadro de cada apertura
     * reservaba búferes de 22 MB (medido 17/11: el único cuadro tardío de cada animación, 8 de 11 aperturas).
     * Encendido por omisión (decisión del dueño 03/12: fluidez). Ojo: con alfa 0 la ventana sigue contando como superposición
     * visible y Android muestra "Surface Dual se muestra sobre otras apps"; con INVISIBLE no (F7/plan/notificaciones.md).
     * setprop debug.sd.launcher.panel_vivo 0 (y reiniciar el launcher) = INVISIBLE, sin aviso pero con tirones (A/B).
     */
    void mostrar(View r, boolean si) {
        if (!VIVO) { r.setVisibility(si ? View.VISIBLE : View.INVISIBLE); return; }
        WindowManager.LayoutParams p = (WindowManager.LayoutParams) r.getLayoutParams();
        int f = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        p.alpha = si ? 1f : 0f;
        p.flags = si ? p.flags & ~f : p.flags | f;
        try { wm.updateViewLayout(r, p); } catch (IllegalArgumentException e) { Log.w(TAG, "ventana ya quitada", e); }
    }
    static final boolean VIVO = !Widgets.prop("debug.sd.launcher.panel_vivo").equals("0");

    void quitar(View r) {
        r.animate().cancel();
        try { wm.removeViewImmediate(r); } catch (IllegalArgumentException ignored) { }
    }

    /** Entrada Fluent: sube (o baja) y aparece con desaceleración, en una capa de GPU mientras dura. */
    void entrar(View v, float desdeY, float escala, long retraso) { entrar(v, desdeY, escala, retraso, Fluent.NORMAL); }

    void entrar(View v, float desdeY, float escala, long retraso, long ms) {
        if (armando != null) armando.alAbrir.add(() -> entrar(v, desdeY, escala, retraso, ms));   // se repite en cada apertura
        v.setAlpha(0f); v.setTranslationY(desdeY); v.setScaleX(escala); v.setScaleY(escala);
        v.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f).setStartDelay(retraso).setDuration(ms).setInterpolator(entrada).withLayer();
    }

    /**
     * Velo muy suave detrás de ajustes y avisos: dice "toca fuera para cerrar" sin tapar la app. (Medido 17/11: pasarlo a
     * FLAG_DIM_BEHIND de SurfaceFlinger no mejora los tirones —SF compone la pantalla entera igual—; se queda así.)
     */
    void velo() {
        View v = new View(ctx);
        v.setBackgroundColor(0x33000000);
        raiz.addView(v, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        Runnable fundir = () -> { v.setAlpha(0f); v.animate().alpha(1f).setDuration(Fluent.RAPIDO).setInterpolator(entrada); };
        fundir.run();
        if (armando != null) armando.alAbrir.add(fundir);
    }

    /** Tarjeta flotante de acrílico oscuro (arriba a la izquierda o a la derecha). */
    LinearLayout tarjeta(int ancho, int gravedad) {
        LinearLayout t = new LinearLayout(ctx);
        t.setOrientation(LinearLayout.VERTICAL);
        t.setPadding(dp(18), dp(16), dp(18), dp(18));
        t.setBackground(new Vidrio.Placa(t, dp(Fluent.CONTENEDOR), 0xB31C1C21));   // el fondo difuminado detrás (foto N)
        t.setElevation(dp(24));
        t.setClickable(true);   // los toques dentro no llegan a la raíz (que cierra)
        FrameLayout.LayoutParams l = new FrameLayout.LayoutParams(ancho, ViewGroup.LayoutParams.WRAP_CONTENT, gravedad);
        boolean abajo = (gravedad & Gravity.VERTICAL_GRAVITY_MASK) == Gravity.BOTTOM;   // modo escritorio: sobre la barra, como Windows 11
        l.topMargin = barraEstado() + dp(8);   // abajo también: una tarjeta muy alta no se mete bajo la barra de estado
        if (abajo) l.bottomMargin = dp(Barra.ALTO + 12);
        l.leftMargin = l.rightMargin = dp(16);
        raiz.addView(t, l);
        t.setPivotX((gravedad & Gravity.END) == Gravity.END ? ancho : 0);
        if (!abajo) t.setPivotY(0);
        entrar(t, abajo ? dp(16) : -dp(16), .96f, 0);
        tarjeta = t;
        salidaY = abajo ? dp(10) : -dp(10);
        return t;
    }

    // ---------- ventana de apps (como el menú Inicio de Windows 11) ----------

    final List<Inicio.App> todasApps = new ArrayList<>(), vistaApps = new ArrayList<>();
    Runnable tarjetasApps;   // rehace Anclado y las tarjetas de la ventana de apps si cambiaron sus apps o las ancladas

    /**
     * Ventanita flotante con todas las apps, encima de lo que haya (F7/plan/ventana_apps.md). La pide el visor (tres dedos,
     * tecla Windows en el inicio) con la orden VENTANA_APPS. Orden: el del cajón, con cada carpeta abierta en su sitio (la
     * lista es la del inicio: no se carga otra). Buscador arriba; flechas, Intro y escribir para buscar; Esc, tocar fuera o la
     * misma orden la cierran.
     */
    void armarApps() {
        int[] p = pantalla();
        int ancho = Math.min(dp(640), p[0] - dp(32)), alto = Math.max(dp(240), Math.min(dp(640), p[1] - barraEstado() - dp(160)));
        LinearLayout t = new LinearLayout(ctx);
        t.setOrientation(LinearLayout.VERTICAL);
        t.setBackground(new Vidrio.Placa(t, dp(Fluent.CONTENEDOR), 0xB31C1C21));
        t.setElevation(dp(24));
        t.setClickable(true);   // los toques dentro no llegan a la raíz (que cierra)
        FrameLayout.LayoutParams l = new FrameLayout.LayoutParams(ancho, alto, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        int base = Barra.activa ? dp(Barra.ALTO + 12) : dp(136);   // sobre el dock o, en modo escritorio, sobre la barra (como Inicio de Windows)
        l.bottomMargin = base;
        raiz.addView(t, l);
        raiz.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);   // alternar() pide el foco: se lo queda el buscador
        LinearLayout pie = fila();
        raiz.setOnApplyWindowInsetsListener((v, in) -> {   // teclado en pantalla: la tarjeta sube y encoge para no quedar debajo
            int ime = in.getInsets(android.view.WindowInsets.Type.ime()).bottom;
            l.bottomMargin = Math.max(base, ime + dp(12));
            l.height = Math.min(alto, v.getHeight() > 0 ? Math.max(0, v.getHeight() - l.bottomMargin - barraEstado() - dp(16)) : alto);   // nunca por encima del hueco
            pie.setVisibility(l.height < dp(300) ? View.GONE : View.VISIBLE);   // poco sitio: el buscador y la rejilla antes que el pie (Codex r2-r3)
            t.setLayoutParams(l);
            return in;
        });

        // Como Inicio de Windows 11 (pedido del dueño 4/12): franja de arriba más oscura con el buscador en píldora, "Todo" con la
        // rejilla y franja de abajo con el usuario y el botón de encendido. Sin Recomendado. 1.1.2 (F7/plan/escritorio_112_tandaA.md):
        // Anclado, "Todo" por categorías y la tuerca de Ajustes.
        int r8 = dp(Fluent.CONTENEDOR);
        LinearLayout arriba = new LinearLayout(ctx);
        arriba.setPadding(dp(32), dp(24), dp(32), dp(16));
        GradientDrawable fa = new GradientDrawable();
        fa.setColor(0x26000000);
        fa.setCornerRadii(new float[]{r8, r8, r8, r8, 0, 0, 0, 0});
        arriba.setBackground(fa);
        t.addView(arriba, lleno(0));
        FrameLayout pildora = new FrameLayout(ctx);
        pildora.setBackground(fondo(0xCC1F1F1F, BORDE, 18));
        arriba.addView(pildora, margen(0, 0, 0, 0, 1, ViewGroup.LayoutParams.MATCH_PARENT, dp(36)));
        LinearLayout barra = fila();
        barra.setPadding(dp(14), 0, dp(8), 0);
        pildora.addView(barra, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        View raya = new View(ctx);   // subrayado de color con el foco, como el de Windows
        GradientDrawable fr = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[]{Tema.acento, 0xFFB57BFF, 0xFFFF9F5A});
        fr.setCornerRadius(dp(1));
        raya.setBackground(fr);
        pildora.addView(raya, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(2), Gravity.BOTTOM));
        ImageView lupa = new ImageView(ctx);
        lupa.setImageDrawable(icono("ic_search", TEXTO2));
        barra.addView(lupa, new LinearLayout.LayoutParams(dp(16), dp(16)));
        EditText b = new EditText(ctx);
        b.setHint(Idioma.t("Buscar aplicaciones y configuraciones", "Search for apps and settings"));
        b.setOnFocusChangeListener((v, f) -> raya.setVisibility(f ? View.VISIBLE : View.INVISIBLE));
        estilo(b, 14, false, Color.WHITE);
        b.setHintTextColor(TEXTO3);
        b.setSingleLine(true);
        b.setBackground(null);
        b.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_GO);
        b.setPadding(dp(10), 0, dp(8), 0);
        barra.addView(b, margen(0, 0, 0, 0, 1, 0, ViewGroup.LayoutParams.MATCH_PARENT));
        GridView g = rejilla(vistaApps, b, false);   // con búsqueda: la lista plana de resultados
        g.setVisibility(View.GONE);
        LinearLayout cats = new LinearLayout(ctx);   // sin búsqueda: Anclado y "Todo" por categorías
        cats.setOrientation(LinearLayout.VERTICAL);
        ScrollView sv = new ScrollView(ctx);
        sv.setVerticalScrollBarEnabled(false);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        sv.addView(cats);
        FrameLayout zona = new FrameLayout(ctx);
        zona.addView(sv);
        zona.addView(g);
        t.addView(zona, margen(dp(24), 0, dp(24), dp(8), 1, ViewGroup.LayoutParams.MATCH_PARENT, 0));

        pie.setPadding(dp(32), 0, dp(24), 0);
        GradientDrawable fp = new GradientDrawable();
        fp.setColor(0x33000000);
        fp.setCornerRadii(new float[]{0, 0, 0, 0, r8, r8, r8, r8});
        pie.setBackground(fp);
        ImageView foto = new ImageView(ctx);
        foto.setBackground(fondo(0x33FFFFFF, 0, 16));
        foto.setClipToOutline(true);   // la foto, en círculo (el contorno es el del fondo)
        foto.setScaleType(ImageView.ScaleType.CENTER_CROP);
        pie.addView(foto, new LinearLayout.LayoutParams(dp(32), dp(32)));
        TextView nombre = texto("", 13, false, Color.WHITE);
        nombre.setPadding(dp(12), 0, dp(12), 0);
        pie.addView(nombre, peso());
        ImageView tuerca = botonIcono("ic_settings_24dp", 40, v -> abrirAjustes(Settings.ACTION_SETTINGS));   // la tuerca, junto al encendido
        tuerca.setContentDescription(Idioma.t("Configuración", "Settings"));
        pie.addView(tuerca);
        ImageView power = botonIcono("ic_lock_power_off", 40, this::menuEncendido);
        power.setContentDescription(Idioma.t("Inicio/Apagado", "Power"));
        pie.addView(power);
        t.addView(pie, margen(0, 0, 0, 0, 0, ViewGroup.LayoutParams.MATCH_PARENT, dp(64)));

        Drawable engrane = icono("ic_settings_24dp", Color.WHITE);
        Runnable primera = () -> { if (g.getVisibility() == View.VISIBLE && !vistaApps.isEmpty()) abrirApp(vistaApps.get(0)); };   // sin búsqueda, nada (Windows)
        b.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int c, int d) { }
            @Override public void onTextChanged(CharSequence s, int a, int c, int d) { }
            @Override public void afterTextChanged(android.text.Editable s) {
                String q = Inicio.normalizar(s.toString().trim());
                vistaApps.clear();
                int primeras = 0, ajustes = 0;
                for (Inicio.App a : todasApps) {
                    String n = Inicio.normalizar(a.nombre);
                    if (q.isEmpty()) vistaApps.add(a);
                    else if (n.startsWith(q) || n.contains(" " + q)) vistaApps.add(primeras++, a);   // mejor coincidencia primero, como Windows
                    else if (n.contains(q)) vistaApps.add(a);
                }
                for (String[] a : q.isEmpty() ? new String[0][] : Inicio.AJUSTES) {   // también Ajustes de Android ("wifi", "pantalla"...): la lista del cajón
                    String n = Idioma.t(a[0], a[3]);
                    if (ajustes == 4 || a[2].equals("fondo") || !(Inicio.normalizar(n).contains(q) || Inicio.normalizar(a[1]).contains(q))) continue;   // fondo: hoja del inicio, no un intent
                    Inicio.App x = new Inicio.App();   // comp null = ajuste; pkg = su acción
                    x.nombre = n; x.pkg = a[2]; x.icono = engrane;
                    vistaApps.add(x); ajustes++;
                }
                ((BaseAdapter) g.getAdapter()).notifyDataSetChanged();
                g.setSelection(0);
                g.setVisibility(q.isEmpty() ? View.GONE : View.VISIBLE);
                sv.setVisibility(q.isEmpty() ? View.VISIBLE : View.GONE);
            }
        });
        b.setOnEditorActionListener((v, accion, e) -> {   // Intro abre la primera, como Inicio de Windows (una vez: llega al bajar la tecla)
            if (e == null || e.getAction() == KeyEvent.ACTION_DOWN) primera.run();
            return true;
        });
        b.setOnKeyListener((v, k, e) -> {   // flecha abajo: a los resultados (sin búsqueda, Android baja a la primera tarjeta)
            if (k != KeyEvent.KEYCODE_DPAD_DOWN || vistaApps.isEmpty() || g.getVisibility() != View.VISIBLE) return false;
            if (e.getAction() == KeyEvent.ACTION_DOWN) { g.requestFocus(); g.setSelection(0); }
            return true;
        });
        List<Object> hechas = new ArrayList<>();   // con qué apps y ancladas se armaron estas tarjetas (null las separa)
        tarjetasApps = () -> {
            Inicio ini = Inicio.instancia;
            List<Inicio.App> anc = new ArrayList<>();
            if (ini != null) for (String c : ini.ancladasInicio()) { Inicio.App a = ini.anclada(c); if (a != null) anc.add(a); }   // desinstaladas fuera
            List<Object> firma = new ArrayList<>(todasApps); firma.add(null); firma.addAll(anc);   // las mismas apps (objetos) y ancladas: no se rehace
            if (!firma.equals(hechas)) { hechas.clear(); hechas.addAll(firma); categorias(cats, anc, b); }
        };
        armando.refrescar = () -> {   // cada apertura: la lista de ahora, sin búsqueda, arriba del todo
            Bitmap f = fotoWindows();
            if (f != null) { foto.setImageBitmap(f); foto.setPadding(0, 0, 0, 0); }
            else { foto.setImageDrawable(icono("ic_account_circle", Color.WHITE)); int m = dp(4); foto.setPadding(m, m, m, m); }
            nombre.setText(nombreUsuario());
            b.post(b::requestFocus);   // escribir ya al abrir: tras abrir una app desde aquí, alternar() dejaba el foco fuera del buscador (4/12)
            todasApps.clear();
            Inicio ini = Inicio.instancia;
            if (ini != null) todasApps.addAll(Orden.aplanar(ini.itemsCajon, ini.visibles));
            tarjetasApps.run();
            if (b.length() > 0) b.setText("");   // afterTextChanged esconde la rejilla de resultados
            sv.scrollTo(0, 0);
        };
        entrar(t, dp(24), 1f, 0, Fluent.RAPIDO);
        tarjeta = t;
        salidaY = dp(24);
    }

    /** Sin búsqueda, como Inicio de Windows 11: "Anclado" (si hay) y "Todo" con una tarjeta por grupo (Categorias.tarjetas: las de
     *  Categorias con apps y las del dueño). Cada app, en el orden del cajón. Con ratón: arrastrar una app a otra tarjeta la deja
     *  allí; clic derecho en "Todo" o en una tarjeta, "Nuevo grupo" (y "Eliminar grupo" en las suyas). Dueño, 5/12/2026. */
    void categorias(LinearLayout cats, List<Inicio.App> anc, EditText b) {
        cats.removeAllViews();
        if (!anc.isEmpty()) { cats.addView(titulo(Idioma.t("Anclado", "Pinned"))); cats.addView(rejilla(anc, b, true)); }
        Runnable rehacer = () -> categorias(cats, anc, b);
        TextView todo = titulo(Idioma.t("Todo", "All"));
        menuGrupo(todo, null, rehacer);
        cats.addView(todo);
        android.content.SharedPreferences gp = ctx.getSharedPreferences("grupos", Context.MODE_PRIVATE);
        int[] gr = new int[todasApps.size()];
        String[] mv = new String[gr.length];
        for (int i = 0; i < gr.length; i++) { gr[i] = todasApps.get(i).grupo; mv[i] = gp.getString("app:" + todasApps.get(i).pkg, null); }
        int slop = ViewConfiguration.get(ctx).getScaledTouchSlop();
        for (Map.Entry<String, List<Integer>> t : Categorias.tarjetas(gr, mv, nombresGrupos(gp)).entrySet()) {
            String clave = t.getKey();
            List<Inicio.App> apps = new ArrayList<>();
            for (int i : t.getValue()) apps.add(todasApps.get(i));
            LinearLayout c = new LinearLayout(ctx);
            c.setOrientation(LinearLayout.VERTICAL);
            c.setPadding(0, dp(12), 0, dp(4));
            c.setBackground(fondo(SUPERFICIE, BORDE, Fluent.CONTENEDOR));
            String[] g0 = clave.startsWith("#") ? Categorias.GRUPOS[Integer.parseInt(clave.substring(1))] : new String[]{ clave, clave };
            TextView n = texto(Idioma.t(g0[0], g0[1]), 13, true, TEXTO2);
            n.setPadding(dp(14), 0, dp(14), 0);
            menuGrupo(n, clave, rehacer);
            c.addView(n);
            if (apps.isEmpty()) {
                TextView v = texto(Idioma.t("Arrastra apps aquí", "Drag apps here"), 12, false, TEXTO3);
                v.setPadding(dp(14), dp(12), dp(14), dp(12));
                c.addView(v);
            }
            GridView g = rejilla(apps, b, true);
            boolean[] arrastre = {false};
            float[] d = new float[2];
            g.setOnTouchListener((v, e) -> {   // las celdas no se quedan el toque: aquí llega todo lo que no sea su clic derecho
                boolean raton = e.isFromSource(android.view.InputDevice.SOURCE_MOUSE);
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) g.setLongClickable(!raton);   // mantener con el ratón arrastra, no abre el menú (Windows)
                if (!raton) return false;   // con el dedo: mantener = menú, deslizar = desplazar
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    d[0] = e.getX(); d[1] = e.getY(); arrastre[0] = false;
                    if ((e.getButtonState() & MotionEvent.BUTTON_SECONDARY) != 0) { arrastre[0] = true; mostrarMenuGrupo(v, clave, rehacer); return true; }   // hueco de la tarjeta; arrastre: el resto del clic también es nuestro (su UP en la rejilla abría la última app tocada, medido 5/12)
                    v.getParent().requestDisallowInterceptTouchEvent(true);   // el ScrollView no se lleva el arrastre (con ratón, la rueda desplaza)
                    return false;
                }
                int pos = g.pointToPosition((int) d[0], (int) d[1]);
                if (e.getActionMasked() != MotionEvent.ACTION_MOVE || arrastre[0] || pos < 0 || Math.hypot(e.getX() - d[0], e.getY() - d[1]) < slop) return arrastre[0];
                arrastre[0] = true;
                MotionEvent x = MotionEvent.obtain(e); x.setAction(MotionEvent.ACTION_CANCEL); g.onTouchEvent(x); x.recycle();   // sin clic al soltar
                View celda = g.getChildAt(pos - g.getFirstVisiblePosition());
                celda.startDragAndDrop(null, new View.DragShadowBuilder(celda), new String[]{ apps.get(pos).pkg }, 0);   // String[]: el inicio solo atiende Inicio.App
                return true;
            });
            c.addView(g);
            c.setOnDragListener((v, e) -> {
                if (!(e.getLocalState() instanceof String[])) return false;
                switch (e.getAction()) {
                    case android.view.DragEvent.ACTION_DRAG_ENTERED: v.setBackground(fondo(SUPERFICIE, Tema.acento, Fluent.CONTENEDOR)); break;
                    case android.view.DragEvent.ACTION_DRAG_EXITED: case android.view.DragEvent.ACTION_DRAG_ENDED: v.setBackground(fondo(SUPERFICIE, BORDE, Fluent.CONTENEDOR)); break;
                    case android.view.DragEvent.ACTION_DROP:
                        String pkg = ((String[]) e.getLocalState())[0];
                        boolean suya = false;   // vuelve a su grupo de siempre: se olvida (si cambian las reglas, la sigue)
                        for (Inicio.App a : todasApps) if (a.pkg.equals(pkg) && clave.equals("#" + a.grupo)) suya = true;
                        if (suya) gp.edit().remove("app:" + pkg).apply(); else gp.edit().putString("app:" + pkg, clave).apply();
                        v.post(rehacer);
                        break;
                }
                return true;
            });
            cats.addView(c, margen(0, 0, 0, dp(12), 0, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
    }

    /** Clic derecho (o mantener con el dedo) en un título de "Todo": el menú de grupos. */
    void menuGrupo(TextView t, String clave, Runnable rehacer) {
        t.setOnTouchListener((v, e) -> {
            if (e.getActionMasked() != MotionEvent.ACTION_DOWN || (e.getButtonState() & MotionEvent.BUTTON_SECONDARY) == 0) return false;
            mostrarMenuGrupo(v, clave, rehacer);
            return true;
        });
        t.setOnLongClickListener(v -> { mostrarMenuGrupo(v, clave, rehacer); return true; });
    }

    /** Los grupos del dueño, uno por línea (Anclas.leer no vale: corta en "/"). */
    static List<String> nombresGrupos(android.content.SharedPreferences gp) {
        List<String> l = new ArrayList<>();
        for (String n : gp.getString("nombres", "").split("\n")) if (!n.isEmpty() && !l.contains(n)) l.add(n);
        return l;
    }

    void mostrarMenuGrupo(View ancla, String clave, Runnable rehacer) {
        android.content.SharedPreferences gp = ctx.getSharedPreferences("grupos", Context.MODE_PRIVATE);
        List<String> suyas = nombresGrupos(gp);
        android.widget.PopupMenu m = new android.widget.PopupMenu(ctx, ancla);
        m.getMenu().add(0, 1, 0, Idioma.t("Nuevo grupo", "New group")).setOnMenuItemClickListener(x -> {
            EditText e = new EditText(ctx);
            e.setSingleLine();
            AlertDialog d = new AlertDialog.Builder(ctx).setTitle(Idioma.t("Nombre del grupo", "Group name"))
                    .setPositiveButton(Idioma.t("Aceptar", "OK"), (di, i) -> {
                        String n = e.getText().toString().replace("\n", " ").replaceFirst("^[#\\s]+", "").trim();   // "#" es de las claves de Categorias
                        List<String> l = nombresGrupos(gp);
                        if (n.isEmpty() || l.contains(n)) return;
                        l.add(n);
                        gp.edit().putString("nombres", String.join("\n", l)).apply();
                        rehacer.run();
                    })
                    .setNegativeButton(Idioma.t("Cancelar", "Cancel"), null).create();
            d.setView(e, dp(20), dp(8), dp(20), 0);   // con margen, como el resto de diálogos
            e.setOnEditorActionListener((v, a, k) -> {   // Enter acepta, como Windows (antes pasaba el foco a "Cancelar")
                if (k == null || k.getAction() == android.view.KeyEvent.ACTION_DOWN) d.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
                return true;
            });
            superponer(d);
            return true;
        });
        if (clave != null && suyas.contains(clave)) m.getMenu().add(0, 2, 0, Idioma.t("Eliminar grupo", "Delete group")).setOnMenuItemClickListener(x -> {
            suyas.remove(clave);
            android.content.SharedPreferences.Editor ed = gp.edit().putString("nombres", String.join("\n", suyas));
            for (Map.Entry<String, ?> en : gp.getAll().entrySet()) if (en.getKey().startsWith("app:") && clave.equals(en.getValue())) ed.remove(en.getKey());   // sus apps vuelven a su grupo
            ed.apply();
            rehacer.run();
            return true;
        });
        Inicio ini = Inicio.instancia;
        if (ini == null) { m.show(); return; }
        ini.tocando = false;   // menú con foco: Esc y clic fuera lo cierran
        ini.mostrarMenu(m, ancla);
    }

    TextView titulo(String s) {
        TextView t = texto(s, 14, true, Color.WHITE);
        t.setPadding(dp(12), dp(16), 0, dp(8));
        return t;
    }

    /** Tras anclar o desanclar de Inicio con la ventana de apps abierta: se ve ya, sin borrar la búsqueda. */
    void refrescarApps() { if ("apps".equals(abierto) && tarjetasApps != null) tarjetasApps.run(); }

    /**
     * Una rejilla de la ventana de apps: la de resultados o, con entera (mide todas sus filas; desplaza el ScrollView), la de
     * Anclado y la de cada tarjeta. Clic abre; mantener o clic derecho, el menú de la app; Intro abre la elegida; escribir busca.
     */
    GridView rejilla(List<Inicio.App> lista, EditText b, boolean entera) {
        GridView g = !entera ? new GridView(ctx) : new GridView(ctx) {
            @Override protected void onMeasure(int w, int h) { super.onMeasure(w, MeasureSpec.makeMeasureSpec(Integer.MAX_VALUE >> 2, MeasureSpec.AT_MOST)); }
        };
        g.setNumColumns(GridView.AUTO_FIT);
        g.setColumnWidth(dp(96));
        g.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        g.setVerticalSpacing(dp(4));
        g.setSelector(fondo(0x1FFFFFFF, 0, Fluent.CONTROL));   // la celda elegida con flechas (y la pulsada)
        g.setDrawSelectorOnTop(false);
        g.setVerticalScrollBarEnabled(false);
        g.setOverScrollMode(View.OVER_SCROLL_NEVER);
        BaseAdapter ad = new BaseAdapter() {
            @Override public int getCount() { return lista.size(); }
            @Override public Object getItem(int i) { return lista.get(i); }
            @Override public long getItemId(int i) { return i; }
            @Override public View getView(int i, View reciclada, ViewGroup padre) {
                LinearLayout c = (LinearLayout) reciclada;
                if (c == null) {
                    c = new LinearLayout(ctx);
                    c.setOrientation(LinearLayout.VERTICAL);
                    c.setGravity(Gravity.CENTER_HORIZONTAL);
                    c.setPadding(dp(4), dp(10), dp(4), dp(8));
                    GradientDrawable sobre = fondo(0x14FFFFFF, 0, Fluent.CONTROL);   // ratón encima (las celdas de una GridView no se marcan solas)
                    sobre.setAlpha(0);
                    c.setBackground(sobre);
                    c.setOnHoverListener((v, e) -> { sobre.setAlpha(e.getAction() == MotionEvent.ACTION_HOVER_EXIT ? 0 : 255); return false; });
                    c.addView(new ImageView(ctx), new LinearLayout.LayoutParams(dp(40), dp(40)));
                    c.setOnTouchListener((v, e) -> {   // clic derecho = el menú de la app del inicio, junto al cursor
                        if (e.getActionMasked() != MotionEvent.ACTION_DOWN || (e.getButtonState() & MotionEvent.BUTTON_SECONDARY) == 0 || Inicio.instancia == null || ((Inicio.App) v.getTag()).comp == null) return false;
                        Inicio.instancia.menuDesde(v, (Inicio.App) v.getTag(), e, true);
                        return true;
                    });
                    TextView n = texto("", 12, false, Color.WHITE);
                    n.setGravity(Gravity.CENTER);
                    n.setMaxLines(1);
                    n.setEllipsize(TextUtils.TruncateAt.END);
                    c.addView(n, margen(0, dp(6), 0, 0, 0, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                }
                Inicio.App a = lista.get(i);
                c.getBackground().setAlpha(0);   // reciclada: sin el hover de la app que mostraba antes
                Drawable.ConstantState cs = a.icono.getConstantState();   // copia: un Drawable compartido con el inicio no puede tener dos tamaños
                ((ImageView) c.getChildAt(0)).setImageDrawable(cs != null ? cs.newDrawable() : a.icono);
                ((TextView) c.getChildAt(1)).setText(a.nombre);
                c.setContentDescription(a.nombre);
                c.setTag(a);
                return c;
            }
        };
        g.setAdapter(ad);
        g.setOnItemClickListener((pa, v, i, id) -> abrirApp(lista.get(i)));
        g.setOnItemLongClickListener((pa, v, i, id) -> { if (Inicio.instancia == null || lista.get(i).comp == null) return false; Inicio.instancia.menuDesde(v, lista.get(i), null, true); return true; });
        g.setOnKeyListener((v, k, e) -> {
            if (e.isPrintingKey() && !e.isCtrlPressed()) { b.requestFocus(); b.setSelection(b.length()); return b.dispatchKeyEvent(e); }   // escribir = buscar
            if (k != KeyEvent.KEYCODE_ENTER && k != KeyEvent.KEYCODE_NUMPAD_ENTER && k != KeyEvent.KEYCODE_DPAD_CENTER) return false;
            int i = g.getSelectedItemPosition();
            if (e.getAction() == KeyEvent.ACTION_UP && i >= 0 && i < lista.size()) abrirApp(lista.get(i));
            return true;
        });
        if (entera) g.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> pa, View v, int i, long id) { if (v != null) v.requestRectangleOnScreen(new android.graphics.Rect(0, 0, v.getWidth(), v.getHeight())); }   // con flechas, el ScrollView sigue a la elegida
            @Override public void onNothingSelected(android.widget.AdapterView<?> pa) { }
        });
        return g;
    }

    /** Botón de encendido del pie (como el de Inicio de Windows): las órdenes de siempre (botonEscritorio, AWindows.volver). */
    void menuEncendido(View ancla) {
        Inicio ini = Inicio.instancia;
        if (ini == null) return;
        android.widget.PopupMenu m = new android.widget.PopupMenu(ctx, ancla);   // ids distintos: mostrarMenu actúa por id
        if (Barra.activa) m.getMenu().add(0, 1, 0, Idioma.t("Modo tableta", "Tablet mode")).setOnMenuItemClickListener(x -> {   // en tableta no hay a dónde volver
            cerrar();
            int anuncios = Barra.anuncios;   // un anuncio del agente posterior manda sobre esta respuesta
            Inicio.peticionAgente(ctx, "escritorio off", r -> { if (Barra.anuncios == anuncios) Barra.modo(ctx, r.trim().equals("on")); }, () -> Toast.makeText(ctx, Idioma.t("No se pudo cambiar el modo escritorio", "Couldn't change desktop mode"), Toast.LENGTH_SHORT).show());
            return true;
        });
        m.getMenu().add(0, 2, 0, Idioma.t("Suspender", "Sleep")).setOnMenuItemClickListener(x -> { cerrar(); AWindows.volver(ctx, false); return true; });
        m.getMenu().add(0, 3, 0, Idioma.t("Apagar", "Shut down")).setOnMenuItemClickListener(x -> { cerrar(); AWindows.volver(ctx, true); return true; });
        ini.tocando = false;   // menú con foco: Esc y clic fuera lo cierran
        ini.mostrarMenu(m, ancla);
    }

    // Usuario del pie: el de Windows. El visor lo manda por 4445 al conectar: "usuario <nombre UTF-8 en hex> [<foto JPEG en base64>]".
    // Datos personales: solo viajan Visor -> VM y quedan en las preferencias del launcher; nunca a registros.
    static void usuarioDelVisor(Context c, String l) {
        if (!l.matches("usuario (?:[0-9A-Fa-f]{2}){1,128}(?: [A-Za-z0-9+/]{4,11000}={0,2})?")) return;
        String[] p = l.split(" ");
        c.getSharedPreferences("usuario", Context.MODE_PRIVATE).edit().putString("nombre", p[1]).putString("foto", p.length > 2 ? p[2] : "").apply();
    }

    Bitmap fotoWin; String fotoDe = "";   // la foto ya decodificada y de qué texto salió
    Bitmap fotoWindows() {
        String f = ctx.getSharedPreferences("usuario", Context.MODE_PRIVATE).getString("foto", "");
        if (!f.equals(fotoDe)) {
            fotoDe = f; fotoWin = null;
            try {
                byte[] b = android.util.Base64.decode(f, android.util.Base64.DEFAULT);
                BitmapFactory.Options o = new BitmapFactory.Options(); o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(b, 0, b.length, o);
                if (o.outWidth > 0 && o.outWidth <= 512 && o.outHeight > 0 && o.outHeight <= 512) fotoWin = BitmapFactory.decodeByteArray(b, 0, b.length);
            }
            catch (IllegalArgumentException e) { }
        }
        return fotoWin;
    }

    /** El nombre de la cuenta de Windows; sin él (visor viejo), el del usuario de Android. */
    String nombreUsuario() {
        String h = ctx.getSharedPreferences("usuario", Context.MODE_PRIVATE).getString("nombre", "");
        if (!h.isEmpty()) {
            byte[] b = new byte[h.length() / 2];
            for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
            return new String(b, java.nio.charset.StandardCharsets.UTF_8);
        }
        try { String n = ctx.getSystemService(android.os.UserManager.class).getUserName(); if (n != null && !n.isEmpty()) return n; }
        catch (RuntimeException e) { }   // sin permiso para leerlo
        return Idioma.t("Usuario", "User");
    }

    void abrirApp(Inicio.App a) {
        if (a.comp == null) { abrirAjustes(a.pkg); return; }   // un ajuste del buscador (abrirAjustes cierra la ventana)
        Inicio ini = Inicio.instancia;
        if (ini != null) ini.abrir(a);
        else try { ctx.startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(a.comp).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
        catch (ActivityNotFoundException | SecurityException e) { Toast.makeText(ctx, Idioma.t("No se pudo abrir ", "Couldn't open ") + a.nombre, Toast.LENGTH_SHORT).show(); }
        cerrar();
    }

    // ---------- ajustes rápidos ----------

    void armarQs() {
        velo();
        LinearLayout t = tarjeta(dp(400), (Barra.activa ? Gravity.BOTTOM : Gravity.TOP) | Gravity.END);   // en escritorio, abajo a la derecha (red/batería de la barra)

        LinearLayout cab = fila();
        TextClock hora = new TextClock(ctx);
        hora.setFormat12Hour("h:mm");
        hora.setFormat24Hour("H:mm");
        estilo(hora, 26, true, Color.WHITE);
        cab.addView(hora);
        TextClock fecha = new TextClock(ctx);
        fecha.setFormat12Hour(Idioma.t("EEE d 'de' MMM", "EEE, MMM d"));
        fecha.setFormat24Hour(Idioma.t("EEE d 'de' MMM", "EEE, MMM d"));
        estilo(fecha, 14, false, TEXTO2);
        fecha.setPadding(dp(10), dp(6), 0, 0);
        cab.addView(fecha, peso());
        // shortcut: "editar" aún no abre nada (orden y elección de botones pendiente); cuando haga falta, una lista arrastrable.
        cab.addView(botonIcono("ic_mode_edit", 40, v -> Toast.makeText(ctx, Idioma.t("Editar los ajustes rápidos: próximamente", "Editing quick settings: coming soon"), Toast.LENGTH_SHORT).show()));
        cab.addView(botonIcono("ic_lock_power_off", 40, v -> {
            cerrar();
            superponer(AWindows.dialogo(ctx));
        }));
        cab.addView(botonIcono("ic_settings_24dp", 40, v -> abrirAjustes(Settings.ACTION_SETTINGS)));
        t.addView(cab, margen(0, 0, 0, dp(14)));

        WifiManager wifi = ctx.getSystemService(WifiManager.class);
        PowerManager pm = ctx.getSystemService(PowerManager.class);
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        LinearLayout anchos = fila();
        // Wi-Fi: el de Windows (el agente lo sabe); Android sale a Internet por la red de la VM, así que con Internet se ve
        // "Conectado" (17/11: decía "Desactivado" estando en línea, porque Android no tiene Wi-Fi propio).
        android.net.ConnectivityManager cm = ctx.getSystemService(android.net.ConnectivityManager.class);
        Interruptor w = new Interruptor("Wi-Fi", "ic_wifi_signal_4", true, false, (on, mal) -> agente("ajuste wifi " + (on ? "on" : "off"), mal));
        Interruptor bt = new Interruptor("Bluetooth", "ic_qs_bluetooth", true, false, (on, mal) -> agente("ajuste bt " + (on ? "on" : "off"), mal));
        // Mantener pulsado: las redes de Windows (pedido 19/11), que es por donde sale Android. Al abrir, el nombre de la conectada.
        w.vista.setOnLongClickListener(v -> { redesWifi(); return true; });
        botonWifi = w;
        anchos.addView(w.vista, peso());
        anchos.addView(bt.vista, margen(dp(10), 0, 0, 0, 1));
        t.addView(anchos);
        // Avisos de Android en Windows mientras Android está en pausa (apagado = pausa total, como siempre).
        Interruptor avisos = new Interruptor(Idioma.t("Avisos en Windows", "Alerts on Windows"), "ic_notifications_alerted", true, IslaOyente.avisosWin(ctx), (on, mal) -> IslaOyente.ponerAvisosWin(ctx, on));
        // Modo lectura (ESTADO 116): el agente guarda lo que había y lo restaura al quitarlo. Oculto hasta que el agente diga que lo conoce.
        Interruptor lectura = new Interruptor(Idioma.t("Modo lectura", "Reading mode"), "ic_menu_view", true, false, (on, mal) -> agente("lectura " + (on ? "on" : "off"), mal));
        lectura.vista.setVisibility(View.GONE);
        LinearLayout anchos2 = fila();
        anchos2.addView(avisos.vista, peso());
        anchos2.addView(lectura.vista, margen(dp(10), 0, 0, 0, 1));
        t.addView(anchos2, lleno(dp(10)));

        LinearLayout cuadros = fila();
        cuadros.setBackground(fondo(SUPERFICIE, 0, Fluent.CONTENEDOR));
        cuadros.setPadding(dp(6), dp(12), dp(6), dp(10));
        Interruptor girar = new Interruptor(Idioma.t("Girar", "Auto-rotate"), "ic_qs_auto_rotate", false, false, (on, mal) -> {
            try { Settings.System.putInt(ctx.getContentResolver(), Settings.System.ACCELEROMETER_ROTATION, on ? 1 : 0); }
            catch (RuntimeException e) { mal.run(); }   // sin WRITE_SETTINGS (lo concede el agente)
        });
        Interruptor avion = new Interruptor(Idioma.t("Modo avión", "Airplane mode"), "ic_qs_airplane", false, false, (on, mal) -> agente("ajuste avion " + (on ? "on" : "off"), mal));
        Interruptor ahorro = new Interruptor(Idioma.t("Ahorro", "Battery saver"), "ic_qs_battery_saver", false, false, (on, mal) -> agente("ajuste ahorro " + (on ? "on" : "off"), mal));
        Interruptor dnd = new Interruptor(Idioma.t("No molestar", "Do not disturb"), "ic_qs_dnd", false, false, (on, mal) -> {
            // el oyente de notificaciones puede pedirlo sin el permiso de política de "no molestar"
            if (IslaOyente.activo == null) { mal.run(); return; }
            IslaOyente.activo.requestInterruptionFilter(on ? NotificationManager.INTERRUPTION_FILTER_PRIORITY : NotificationManager.INTERRUPTION_FILTER_ALL);
        });
        cuadros.addView(girar.vista, peso());
        cuadros.addView(avion.vista, peso());
        cuadros.addView(ahorro.vista, peso());
        cuadros.addView(dnd.vista, peso());
        t.addView(cuadros, lleno(dp(10)));
        t.addView(botonWindows(), margen(0, dp(10), 0, 0, 0, ViewGroup.LayoutParams.MATCH_PARENT, dp(60)));
        t.addView(botonEscritorio(), lleno(dp(10)));

        LinearLayout barras = new LinearLayout(ctx);
        barras.setOrientation(LinearLayout.VERTICAL);
        barras.setBackground(fondo(SUPERFICIE, 0, Fluent.CONTENEDOR));
        barras.setPadding(dp(14), dp(6), dp(14), dp(6));
        // Brillo y volumen: los de Windows. El agente los oye cambiar en Android y los manda al visor.
        int[] ultimo = {-1, -1};
        Deslizador brillo = new Deslizador(ctx, new Sol(), 0f, v -> {
            int b = Math.round(v * 255);
            if (b == ultimo[0]) return;
            ultimo[0] = b;
            try { Settings.System.putInt(ctx.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, Math.max(1, b)); } catch (RuntimeException ignored) { }
        });
        barras.addView(brillo, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));
        AudioManager am = ctx.getSystemService(AudioManager.class);
        int max = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        Runnable[] bocina = {null};
        Deslizador volumen = new Deslizador(ctx, icono("ic_volume", Color.WHITE), 0f, v -> {
            int i = Math.round(v * max);
            if (i == ultimo[1]) return;
            ultimo[1] = i;
            am.setStreamVolume(AudioManager.STREAM_MUSIC, i, 0);
            bocina[0].run();
        });
        // La bocina silencia de verdad (mute de Android): el deslizador se queda donde estaba; moverlo quita el silencio.
        bocina[0] = () -> volumen.icono = icono(am.isStreamMute(AudioManager.STREAM_MUSIC) ? "ic_audio_vol_mute" : "ic_volume", Color.WHITE);
        volumen.alIcono = () -> {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, am.isStreamMute(AudioManager.STREAM_MUSIC) ? AudioManager.ADJUST_UNMUTE : AudioManager.ADJUST_MUTE, 0);
            bocina[0].run();
        };
        barras.addView(volumen, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));
        t.addView(barras, lleno(dp(10)));

        // Al abrir (la ventana ya está hecha) solo se leen los estados y se rehace la fila de música.
        View[] media = {null};
        armando.refrescar = () -> {
            android.net.NetworkCapabilities nc = cm == null ? null : cm.getNetworkCapabilities(cm.getActiveNetwork());
            w.conectado = nc != null && nc.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            w.poner(w.conectado || (wifi != null && wifi.isWifiEnabled()));
            alVisor("wifi lista", false);
            Inicio.peticionAgente(ctx, "estado", r -> {   // los radios de Windows
                bt.poner(r.contains("bt=on"));
                if (r.contains("wifi=on") || r.contains("wifi=off")) w.poner(r.contains("wifi=on"));
                lectura.vista.setVisibility(r.contains(" lectura=") ? View.VISIBLE : View.GONE);
                lectura.poner(r.contains(" lectura=on"));
            }, null);
            girar.poner(Settings.System.getInt(ctx.getContentResolver(), Settings.System.ACCELEROMETER_ROTATION, 0) == 1);
            avion.poner(Settings.Global.getInt(ctx.getContentResolver(), Settings.Global.AIRPLANE_MODE_ON, 0) == 1);
            ahorro.poner(pm != null && pm.isPowerSaveMode());
            dnd.poner(nm != null && nm.getCurrentInterruptionFilter() > NotificationManager.INTERRUPTION_FILTER_ALL);
            ultimo[0] = ultimo[1] = -1;
            brillo.poner(Settings.System.getInt(ctx.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, 128) / 255f);
            // En silencio Android informa volumen 0: se deja el deslizador donde estaba.
            if (!am.isStreamMute(AudioManager.STREAM_MUSIC)) volumen.poner(am.getStreamVolume(AudioManager.STREAM_MUSIC) / (float) max);
            bocina[0].run();
            MediaController mc = IslaOyente.activo == null ? null : IslaOyente.activo.musica();
            if (media[0] != null) t.removeView(media[0]);   // rehecha en cada apertura: filaMedia lee título y estado una vez (Codex r2)
            media[0] = mc == null ? null : filaMedia(mc);
            if (media[0] != null) t.addView(media[0], lleno(dp(10)));
        };
    }

    /** "Cambiar a Windows" grande (pedido 7): la misma acción que el botón de antes del inicio (AWindows.dialogo). */
    View botonWindows() {
        LinearLayout b = fila();
        b.setGravity(Gravity.CENTER);
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{0xFF7AD7FF, Tema.acento, 0xFF3A9BE0});
        g.setCornerRadius(dp(Fluent.CONTROL));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33003049), g, null));
        b.setElevation(dp(4));
        ImageView logo = new ImageView(ctx);
        logo.setImageDrawable(new Logo(0xFF003049));
        b.addView(logo, new LinearLayout.LayoutParams(dp(22), dp(22)));
        TextView t = texto(Idioma.t("Cambiar a Windows", "Switch to Windows"), 16, true, 0xFF003049);
        t.setPadding(dp(12), 0, 0, 0);
        b.addView(t);
        b.setContentDescription(Idioma.t("Cambiar a Windows", "Switch to Windows"));
        b.setOnClickListener(v -> {
            cerrar();
            superponer(AWindows.dialogo(ctx));
        });
        return b;
    }

    /** Logotipo de Windows: cuatro cuadros. */
    static class Logo extends Drawable {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        Logo(int color) { p.setColor(color); }
        @Override public void draw(Canvas c) {
            android.graphics.Rect r = getBounds();
            float h = r.width() * .06f, m = r.width() / 2f;
            c.drawRect(r.left, r.top, r.left + m - h, r.top + m - h, p);
            c.drawRect(r.left + m + h, r.top, r.right, r.top + m - h, p);
            c.drawRect(r.left, r.top + m + h, r.left + m - h, r.bottom, p);
            c.drawRect(r.left + m + h, r.top + m + h, r.right, r.bottom, p);
        }
        @Override public void setAlpha(int a) { p.setAlpha(a); }
        @Override public void setColorFilter(android.graphics.ColorFilter f) { p.setColorFilter(f); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    interface Cambio { void hacer(boolean on, Runnable deshacer); }

    /** Botón de ajuste: ancho (icono en círculo y estado, como Wi-Fi en One UI) o cuadro con nombre debajo (Windows 11). */
    class Interruptor {
        final LinearLayout vista;
        final GradientDrawable forma;
        final ImageView ic;
        TextView estado;
        boolean on, conectado;   // conectado: con Internet dice "Conectado" en vez de "Activado"
        String red;              // Wi-Fi: el nombre de la red de Windows, si se sabe

        Interruptor(String nombre, String icono, boolean ancho, boolean inicial, Cambio cambio) {
            vista = new LinearLayout(ctx);
            forma = new GradientDrawable();
            ic = new ImageView(ctx);
            ic.setImageDrawable(icono(icono, Color.WHITE));
            ic.setScaleType(ImageView.ScaleType.FIT_CENTER);
            FrameLayout caja = new FrameLayout(ctx);
            caja.setBackground(forma);
            caja.setDuplicateParentStateEnabled(true);   // la onda del toque se ve en el cuadro
            int lado = dp(ancho ? 22 : 24);
            caja.addView(ic, new FrameLayout.LayoutParams(lado, lado, Gravity.CENTER));
            if (ancho) {
                vista.setGravity(Gravity.CENTER_VERTICAL);
                vista.setPadding(dp(10), dp(10), dp(12), dp(10));
                vista.setBackground(presionable(fondo(SUPERFICIE, 0, Fluent.CONTROL)));
                forma.setShape(GradientDrawable.OVAL);
                vista.addView(caja, new LinearLayout.LayoutParams(dp(42), dp(42)));
                LinearLayout textos = new LinearLayout(ctx);
                textos.setOrientation(LinearLayout.VERTICAL);
                textos.addView(texto(nombre, 14, true, Color.WHITE));
                estado = texto("", 12, false, TEXTO2);
                textos.addView(estado);
                vista.addView(textos, margen(dp(12), 0, 0, 0, 1));
            } else {
                vista.setOrientation(LinearLayout.VERTICAL);
                vista.setGravity(Gravity.CENTER_HORIZONTAL);
                forma.setCornerRadius(dp(Fluent.CONTROL));
                vista.addView(caja, new LinearLayout.LayoutParams(dp(64), dp(52)));
                TextView n = texto(nombre, 12, false, TEXTO2);
                n.setGravity(Gravity.CENTER);
                n.setPadding(dp(2), dp(6), dp(2), 0);
                vista.addView(n);
                caja.setForeground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, fondo(Color.WHITE, 0, Fluent.CONTROL)));
            }
            vista.setOnClickListener(v -> {
                boolean ahora = !on;
                poner(ahora);
                cambio.hacer(ahora, () -> poner(!ahora));   // falló: vuelve como estaba
            });
            vista.setFocusable(true);   // accesibilidad: interruptor para TalkBack (rol y estado) y activable con teclado
            vista.setContentDescription(nombre);
            vista.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override public void onInitializeAccessibilityNodeInfo(View h, android.view.accessibility.AccessibilityNodeInfo n) {
                    super.onInitializeAccessibilityNodeInfo(h, n);
                    n.setClassName("android.widget.Switch"); n.setCheckable(true); n.setChecked(on);
                }
            });
            poner(inicial);
        }

        void poner(boolean v) {
            on = v;
            vista.setStateDescription(on ? Idioma.t("Activado", "On") : Idioma.t("Desactivado", "Off"));
            forma.setColor(on ? Tema.acento : APAGADO);
            ic.setColorFilter(on ? 0xFF003049 : Color.WHITE);   // glifo oscuro sobre el acento, como Windows 11
            if (estado != null) estado.setText(on ? (red != null ? red : conectado ? Idioma.t("Conectado", "Connected") : Idioma.t("Activado", "On")) : Idioma.t("Desactivado", "Off"));
        }
    }

    void agente(String orden, Runnable mal) { Inicio.peticionAgente(ctx, orden, null, mal); }

    // ---------- redes Wi-Fi de Windows (mantener pulsado el botón Wi-Fi) ----------
    // Android sale a Internet por Windows (virt_wifi + NAT): elegir red es cambiar la de Windows. El visor da la lista por 4445
    // y conecta las que Windows ya tiene guardadas; una nueva (con contraseña) se elige en el panel de redes de Windows: la
    // contraseña nunca pasa por Android ni por el visor.

    static final List<String[]> redes = new ArrayList<>(), redesNuevas = new ArrayList<>();   // { nombre, ssid hex, señal 0-100, banderas }
    static boolean redesListas;   // Windows ya contestó (lista vacía = no ve redes, no "buscando")
    Interruptor botonWifi;
    AlertDialog dialogoWifi;
    LinearLayout listaWifi;

    /** Del visor por 4445: "wifi <ssid hex> <señal> <c|g|n><s|a>" por red (conectada/guardada/nueva, segura/abierta) entre "wifi inicio" y "wifi fin"; "wifi error" = no conectó. Validado: viene de la red. */
    static void wifiDelVisor(Context c, String l) {
        if (l.equals("wifi error")) { HILO.post(() -> { Toast.makeText(c, Idioma.t("No se pudo conectar", "Couldn't connect"), Toast.LENGTH_SHORT).show(); de(c).pintarWifi(); }); return; }
        boolean fin = l.equals("wifi fin"), inicio = l.equals("wifi inicio");
        String[] red = fin || inicio ? null : redDe(l);
        if (!fin && !inicio && red == null) return;
        HILO.post(() -> {
            if (inicio) { redesNuevas.clear(); return; }   // una lista cortada a medias (visor reconectado) no se mezcla con esta
            if (!fin) { if (redesNuevas.size() < 32) redesNuevas.add(red); return; }
            redes.clear(); redes.addAll(redesNuevas); redesNuevas.clear(); redesListas = true;
            Paneles yo = de(c);
            if (yo.botonWifi != null) {
                yo.botonWifi.red = null;
                for (String[] r : redes) if (r[3].charAt(0) == 'c') yo.botonWifi.red = r[0];
                yo.botonWifi.poner(yo.botonWifi.on);
            }
            yo.pintarWifi();
        });
    }

    /** "wifi <ssid hex> <señal> <banderas>" -> { nombre, hex, señal, banderas }; null si la línea no es válida. */
    static String[] redDe(String l) {
        if (!l.matches("wifi ([0-9a-f]{2}){1,32} (100|[0-9]{1,2}) [cgn][sa]")) return null;
        String[] p = l.split(" ");
        byte[] b = new byte[p[1].length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(p[1].substring(2 * i, 2 * i + 2), 16);
        return new String[] { new String(b, java.nio.charset.StandardCharsets.UTF_8), p[1], p[2], p[3] };
    }

    /** Una línea al visor, fuera del hilo principal. avisar: si no hay visor, se dice. */
    void alVisor(String l, boolean avisar) {
        new Thread(() -> {
            if (!AWindows.alVisor(l) && avisar) HILO.post(() -> Toast.makeText(ctx, Idioma.t("Windows no responde", "Windows isn't responding"), Toast.LENGTH_SHORT).show());
        }).start();
    }

    void redesWifi() {
        if (dialogoWifi != null) dialogoWifi.dismiss();
        LinearLayout lista = listaWifi = new LinearLayout(ctx);
        lista.setOrientation(LinearLayout.VERTICAL);
        lista.setPadding(dp(12), dp(8), dp(12), 0);
        ScrollView sv = new ScrollView(ctx);
        sv.addView(lista);
        AlertDialog d = dialogoWifi = new AlertDialog.Builder(ctx).setTitle("Wi-Fi").setView(sv)
                .setNeutralButton(Idioma.t("Abrir redes de Windows", "Open in Windows"), (x, w) -> alVisor("wifi panel", true))
                .setPositiveButton(Idioma.t("Cerrar", "Close"), null).create();
        d.setOnDismissListener(x -> { if (dialogoWifi == d) { dialogoWifi = null; listaWifi = null; } });
        superponer(d);
        pintarWifi();
        alVisor("wifi buscar", true);   // lo que Windows ya sabe, al momento; y busca de nuevo
        for (int ms : new int[] { 3500, 7000 }) HILO.postDelayed(() -> { if (dialogoWifi == d) alVisor("wifi lista", false); }, ms);   // lo encontrado en esa búsqueda (Windows tarda hasta ~4 s)
    }

    void pintarWifi() {
        LinearLayout l = listaWifi;
        if (l == null) return;
        l.removeAllViews();
        if (redes.isEmpty()) { l.addView(vacio(redesListas ? Idioma.t("Windows no ve redes Wi-Fi", "Windows can't find Wi-Fi networks") : Idioma.t("Buscando redes…", "Looking for networks…"))); return; }
        for (String[] r : redes) {
            boolean con = r[3].charAt(0) == 'c', guardada = r[3].charAt(0) != 'n', segura = r[3].charAt(1) == 's';
            LinearLayout f = fila();
            f.setPadding(dp(12), dp(10), dp(12), dp(10));
            f.setBackground(presionable(fondo(0, 0, Fluent.CONTROL)));
            ImageView ic = new ImageView(ctx);
            ic.setImageDrawable(icono("ic_wifi_signal_" + Math.min(4, Integer.parseInt(r[2]) / 20), con ? Tema.acento : Color.WHITE));
            f.addView(ic, new LinearLayout.LayoutParams(dp(26), dp(26)));
            LinearLayout textos = new LinearLayout(ctx);
            textos.setOrientation(LinearLayout.VERTICAL);
            textos.addView(texto(r[0], 15, true, Color.WHITE));
            TextView sub = texto(con ? Idioma.t("Conectada", "Connected") : guardada ? Idioma.t("Guardada: toca para conectar", "Saved: tap to connect") : segura ? Idioma.t("Con contraseña: se elige en Windows", "Secured: choose it in Windows") : Idioma.t("Abierta: se elige en Windows", "Open: choose it in Windows"), 12, false, con ? Tema.acento : TEXTO2);
            textos.addView(sub);
            f.addView(textos, margen(dp(14), 0, 0, 0, 1));
            f.setOnClickListener(v -> {
                if (con) return;
                if (!guardada) { alVisor("wifi panel", true); return; }
                sub.setText(Idioma.t("Conectando…", "Connecting…"));
                alVisor("wifi conectar " + r[1], true);
                // Windows tarda unos segundos en cambiar de red; también con la lista ya cerrada (el botón Wi-Fi dice el nombre)
                for (int ms : new int[] { 3000, 8000 }) HILO.postDelayed(() -> alVisor("wifi lista", false), ms);
            });
            l.addView(f);
        }
    }

    View filaMedia(MediaController mc) {
        LinearLayout f = fila();
        f.setBackground(fondo(SUPERFICIE, 0, Fluent.CONTENEDOR));
        f.setPadding(dp(10), dp(10), dp(8), dp(10));
        MediaMetadata md = mc.getMetadata();
        Bitmap arte = md == null ? null : md.getBitmap(MediaMetadata.METADATA_KEY_ART);
        if (arte == null && md != null) arte = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
        ImageView caratula = new ImageView(ctx);
        caratula.setScaleType(ImageView.ScaleType.CENTER_CROP);
        if (arte != null) caratula.setImageBitmap(arte);
        else caratula.setImageDrawable(iconoPaquete(mc.getPackageName()));
        Isla.redondear(caratula, dp(12));
        f.addView(caratula, new LinearLayout.LayoutParams(dp(48), dp(48)));
        caratula.setOnClickListener(v -> {
            PendingIntent pi = mc.getSessionActivity();
            cerrar();
            if (pi != null) enviar(pi);
        });
        LinearLayout textos = new LinearLayout(ctx);
        textos.setOrientation(LinearLayout.VERTICAL);
        String tit = md == null ? null : md.getString(MediaMetadata.METADATA_KEY_TITLE);
        String art = md == null ? null : md.getString(MediaMetadata.METADATA_KEY_ARTIST);
        textos.addView(texto(TextUtils.isEmpty(tit) ? etiqueta(mc.getPackageName()) : tit, 14, true, Color.WHITE));
        if (!TextUtils.isEmpty(art)) textos.addView(texto(art, 12, false, TEXTO2));
        f.addView(textos, margen(dp(12), 0, dp(4), 0, 1));
        PlaybackState ps = mc.getPlaybackState();
        boolean[] sonando = {ps != null && ps.getState() == PlaybackState.STATE_PLAYING};
        f.addView(botonIcono("ic_media_previous", 36, v -> mc.getTransportControls().skipToPrevious()));
        ImageView[] play = new ImageView[1];
        play[0] = botonIcono(sonando[0] ? "ic_media_pause" : "ic_media_play", 40, v -> {
            if (sonando[0]) mc.getTransportControls().pause(); else mc.getTransportControls().play();
            sonando[0] = !sonando[0];
            play[0].setImageDrawable(icono(sonando[0] ? "ic_media_pause" : "ic_media_play", Color.WHITE));
        });
        f.addView(play[0]);
        f.addView(botonIcono("ic_media_next", 36, v -> mc.getTransportControls().skipToNext()));
        return f;
    }

    // ---------- notificaciones ----------

    void armarNoti(int gravedad, float alto) {
        velo();
        LinearLayout t = tarjeta(dp(380), gravedad);
        t.addView(texto(Idioma.t("Notificaciones", "Notifications"), 18, true, Color.WHITE), margen(dp(4), 0, 0, dp(12)));
        listaNoti = new LinearLayout(ctx);
        listaNoti.setOrientation(LinearLayout.VERTICAL);
        listaNoti.setLayoutTransition(new LayoutTransition());   // al quitar uno, los demás suben suaves
        int maxAlto = (int) (pantalla()[1] * alto);
        ScrollView sv = new ScrollView(ctx) {
            @Override protected void onMeasure(int w, int h) { super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(maxAlto, View.MeasureSpec.AT_MOST)); }
        };
        sv.setVerticalScrollBarEnabled(false);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        sv.addView(listaNoti);
        t.addView(sv);
        LinearLayout pie = fila();
        TextView ajustes = texto(Idioma.t("Ajustes de notificaciones", "Notification settings"), 14, true, Tema.acento);
        ajustes.setPadding(dp(4), dp(10), dp(8), dp(10));
        ajustes.setOnClickListener(v -> abrirAjustes("android.settings.NOTIFICATION_SETTINGS"));
        pie.addView(ajustes, peso());
        TextView borrar = pastilla(Idioma.t("Borrar", "Clear"));
        borrar.setOnClickListener(v -> borrarNoti());
        pie.addView(borrar);
        t.addView(pie, lleno(dp(8)));
        armando.refrescar = this::llenarNoti;
    }

    /** Hora y fecha de la barra (modo escritorio): calendario arriba y los avisos de siempre debajo, abajo a la derecha (Windows 11). */
    void armarCalendario() {
        armarNoti(Gravity.BOTTOM | Gravity.END, .30f);
        LinearLayout t = (LinearLayout) tarjeta;
        TextView dia = texto("", 15, true, Color.WHITE);
        android.widget.CalendarView cal = new android.widget.CalendarView(ctx);
        t.addView(dia, 0, margen(dp(4), 0, 0, dp(4)));
        t.addView(cal, 1, lleno(0));
        Runnable avisos = armando.refrescar;
        armando.refrescar = () -> {   // cada apertura: hoy (la ventana pudo hacerse otro día)
            long hoy = System.currentTimeMillis();
            dia.setText(DateUtils.formatDateTime(ctx, hoy, DateUtils.FORMAT_SHOW_WEEKDAY | DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_SHOW_YEAR));
            cal.setDate(hoy, false, true);
            avisos.run();
        };
    }

    /** Entrar o salir del modo escritorio (§3 D8): lo hace el agente; la barra sale cuando él anuncia el estado (OrdenPanel). */
    View botonEscritorio() {
        TextView b = pastilla(Barra.activa ? Idioma.t("Salir del modo escritorio", "Exit desktop mode") : Idioma.t("Modo escritorio", "Desktop mode"));
        b.setOnClickListener(v -> {
            cerrar();
            int anuncios = Barra.anuncios;   // un anuncio del agente posterior manda sobre esta respuesta
            Inicio.peticionAgente(ctx, "escritorio " + (Barra.activa ? "off" : "on"), r -> { if (Barra.anuncios == anuncios) Barra.modo(ctx, r.trim().equals("on")); }, () -> Toast.makeText(ctx, Idioma.t("No se pudo cambiar el modo escritorio", "Couldn't change desktop mode"), Toast.LENGTH_SHORT).show());
        });
        return b;
    }

    void llenarNoti() {
        if (listaNoti == null) return;
        LayoutTransition lt = listaNoti.getLayoutTransition();
        listaNoti.setLayoutTransition(null);   // rehacer la lista no se anima entera
        listaNoti.removeAllViews();
        List<StatusBarNotification> l = new ArrayList<>();
        try {
            StatusBarNotification[] activas = IslaOyente.activo == null ? null : IslaOyente.activo.getActiveNotifications();
            if (activas != null) for (StatusBarNotification s : activas) if (mostrable(s)) l.add(s);
        } catch (RuntimeException e) { Log.w(TAG, "avisos", e); }
        l.sort((a, b) -> Long.compare(b.getPostTime(), a.getPostTime()));
        for (StatusBarNotification s : l) listaNoti.addView(filaNoti(s), margen(0, 0, 0, dp(6), 0, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (l.isEmpty()) listaNoti.addView(vacio(Idioma.t("No hay notificaciones nuevas", "No new notifications")));
        listaNoti.setLayoutTransition(lt);
    }

    // Los resúmenes de grupo repiten a sus hijos y la multimedia ya está en los ajustes rápidos y en la isla.
    boolean mostrable(StatusBarNotification s) {
        Notification n = s.getNotification();
        return !s.getPackageName().equals(ctx.getPackageName()) && (n.flags & Notification.FLAG_GROUP_SUMMARY) == 0
                && !n.extras.containsKey(Notification.EXTRA_MEDIA_SESSION)
                && !(TextUtils.isEmpty(n.extras.getCharSequence(Notification.EXTRA_TITLE)) && TextUtils.isEmpty(n.extras.getCharSequence(Notification.EXTRA_TEXT)));
    }

    View filaNoti(StatusBarNotification s) {
        Notification n = s.getNotification();
        Deslizable d = new Deslizable(s.isClearable() ? () -> {
            if (IslaOyente.activo != null) IslaOyente.activo.cancelNotification(s.getKey());
        } : null);
        LinearLayout f = new LinearLayout(ctx);
        f.setPadding(dp(12), dp(12), dp(12), dp(12));
        f.setBackground(fondo(SUPERFICIE, 0, Fluent.CONTENEDOR));
        ImageView ic = new ImageView(ctx);
        ic.setImageDrawable(iconoPaquete(s.getPackageName()));
        f.addView(ic, new LinearLayout.LayoutParams(dp(36), dp(36)));
        LinearLayout textos = new LinearLayout(ctx);
        textos.setOrientation(LinearLayout.VERTICAL);
        long ahora = System.currentTimeMillis();
        CharSequence cuando = ahora - s.getPostTime() < DateUtils.MINUTE_IN_MILLIS ? Idioma.t("Ahora", "Now")
                : DateUtils.getRelativeTimeSpanString(s.getPostTime(), ahora, DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE);
        textos.addView(texto(etiqueta(s.getPackageName()) + " · " + cuando, 12, false, TEXTO3));
        CharSequence tit = n.extras.getCharSequence(Notification.EXTRA_TITLE), cuerpo = n.extras.getCharSequence(Notification.EXTRA_TEXT);
        if (!TextUtils.isEmpty(tit)) textos.addView(texto(tit, 14, true, Color.WHITE));
        if (!TextUtils.isEmpty(cuerpo)) {
            TextView c = texto(cuerpo, 13, false, TEXTO2);
            c.setSingleLine(false);
            c.setMaxLines(2);
            textos.addView(c);
        }
        f.addView(textos, margen(dp(12), 0, 0, 0, 1));
        d.addView(f);
        d.setForeground(new RippleDrawable(ColorStateList.valueOf(0x1FFFFFFF), null, fondo(Color.WHITE, 0, Fluent.CONTENEDOR)));
        d.setOnClickListener(v -> {
            cerrar();
            if (n.contentIntent != null) enviar(n.contentIntent);
            if ((n.flags & Notification.FLAG_AUTO_CANCEL) != 0 && IslaOyente.activo != null) IslaOyente.activo.cancelNotification(s.getKey());
        });
        return d;
    }

    void borrarNoti() {
        if (IslaOyente.activo == null || listaNoti == null) return;
        for (int i = 0; i < listaNoti.getChildCount(); i++)
            listaNoti.getChildAt(i).animate().translationX(dp(400)).alpha(0f).setStartDelay(i * 25L).setDuration(Fluent.RAPIDO).setInterpolator(salida).withLayer();
        principal.postDelayed(() -> { if (IslaOyente.activo != null) IslaOyente.activo.cancelAllNotifications(); },
                Fluent.RAPIDO + 25L * listaNoti.getChildCount());
    }

    /** Fila que se descarta deslizándola de lado (más de un tercio del ancho); sin acción, vuelve a su sitio. */
    class Deslizable extends FrameLayout {
        final Runnable alQuitar;
        final int slop = ViewConfiguration.get(ctx).getScaledTouchSlop();
        float x0, y0;
        boolean arrastrando;

        Deslizable(Runnable alQuitar) { super(ctx); this.alQuitar = alQuitar; }

        // Si un hijo se queda con el toque, el deslizamiento lateral se le quita aquí.
        @Override public boolean onInterceptTouchEvent(MotionEvent e) {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) { x0 = e.getRawX(); y0 = e.getRawY(); arrastrando = false; }
            else if (e.getActionMasked() == MotionEvent.ACTION_MOVE && empieza(e)) return true;
            return false;
        }

        boolean empieza(MotionEvent e) {
            float dx = e.getRawX() - x0;
            if (arrastrando || alQuitar == null || Math.abs(dx) <= slop || Math.abs(dx) <= Math.abs(e.getRawY() - y0)) return arrastrando;
            arrastrando = true;
            getParent().requestDisallowInterceptTouchEvent(true);
            return true;
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            float dx = e.getRawX() - x0;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: x0 = e.getRawX(); y0 = e.getRawY(); arrastrando = false; break;
                case MotionEvent.ACTION_MOVE:
                    if (!arrastrando && empieza(e)) {
                        MotionEvent c = MotionEvent.obtain(e);   // sin pulsación ni clic
                        c.setAction(MotionEvent.ACTION_CANCEL);
                        super.onTouchEvent(c);
                        c.recycle();
                    }
                    if (arrastrando) {
                        setTranslationX(dx);
                        setAlpha(1f - Math.min(1f, Math.abs(dx) / getWidth()));
                        return true;
                    }
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (arrastrando) {
                        arrastrando = false;
                        if (Math.abs(dx) > getWidth() / 3f && e.getActionMasked() == MotionEvent.ACTION_UP) {
                            animate().translationX(Math.signum(dx) * getWidth()).alpha(0f).setDuration(Fluent.RAPIDO).setInterpolator(salida).withEndAction(() -> {
                                if (getParent() instanceof ViewGroup) ((ViewGroup) getParent()).removeView(this);
                                alQuitar.run();
                            });
                        } else animate().translationX(0f).alpha(1f).setDuration(Fluent.RAPIDO).setInterpolator(entrada);
                        return true;
                    }
                    break;
            }
            return super.onTouchEvent(e);
        }
    }

    // ---------- multitarea ----------

    void armarRecientes() {
        Vidrio.Fondo f = new Vidrio.Fondo(ctx, 0x59000000);
        raiz.addView(f, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        Runnable fundir = () -> { f.setAlpha(0f); f.animate().alpha(1f).setDuration(Fluent.RAPIDO).setInterpolator(entrada); };   // sin capa: Fondo ya se funde sin ella
        fundir.run();
        armando.alAbrir.add(fundir);
        LinearLayout col = columna();
        // Como la Galaxy Tab (foto A): dos filas completas y, si hay más, se desliza de lado (antes una 3.ª fila salía cortada).
        rejillaTareas = new LinearLayout(ctx);
        rejillaTareas.setOrientation(LinearLayout.HORIZONTAL);
        rejillaTareas.setGravity(Gravity.CENTER);
        rejillaTareas.setPadding(dp(64), barraEstado(), dp(64), 0);
        rejillaTareas.setOnClickListener(v -> cerrar());   // toque entre tarjetas: volver (el desplazable no deja llegar a la raíz)
        android.widget.HorizontalScrollView sv = new android.widget.HorizontalScrollView(ctx);
        sv.setFillViewport(true);   // pocas tarjetas: centradas
        sv.setHorizontalScrollBarEnabled(false);
        sv.addView(rejillaTareas, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        col.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        TextView todo = pastilla(Idioma.t("Cerrar todo", "Close all"));
        todo.setOnClickListener(v -> cerrarTodas());
        col.addView(todo, margen(0, dp(12), 0, dp(20)));
        View dock = dock();
        col.addView(dock, margen(0, 0, 0, dp(28) + (Barra.activa ? dp(Barra.ALTO) : 0)));   // en escritorio, sobre la barra
        tarjeta = sv;
        salidaY = 0f;
        entrar(sv, dp(36), .94f, 0);   // las tarjetas suben y crecen, como Vista de tareas
        entrar(todo, dp(24), 1f, 40);
        entrar(dock, dp(24), 1f, 40);
        armando.refrescar = () -> {
            rejillaTareas.setAlpha(1f); rejillaTareas.setTranslationY(0);   // por si se cerró con "Cerrar todo"
            pintarTareas(ultimasTareas);   // al instante con lo último conocido; la respuesta del agente lo corrige
            Inicio.peticionAgente(ctx, "tareas", r -> {
                String l = sinMarca(r.trim());
                if (!l.equals(ultimasTareas)) { ultimasTareas = l; pintarTareas(l); }
                cargarMiniaturas(l);   // las de antes, ya
                Inicio.peticionAgente(ctx, "minis" + enDisco(l), m -> guardarMiniaturas(m, () -> true), null);   // y las nuevas al llegar
            }, null);
        };
    }

    /** "tarea:paquete:1" (marca de enfocada del modo escritorio, OrdenPanel/Barra) -> "tarea:paquete", que es lo que usan Recientes, el selector y el dock. */
    static String sinMarca(String t) { return t.replaceAll(":[01](,|$)", "$1"); }

    static List<String> paquetes(String l) {
        List<String> r = new ArrayList<>();
        for (String p : l.trim().split(",")) {
            int k = p.indexOf(':');
            if (k > 0 && k < p.length() - 1) r.add(p.substring(k + 1));
        }
        return r;
    }

    void pintarTareas(String l) {
        if (rejillaTareas == null || l.equals(pintado)) return;   // misma lista: las tarjetas ya están (sin rehacer vistas)
        pintado = l;
        rejillaTareas.removeAllViews();
        List<String> pkgs = paquetes(l);
        // Tareas de ayudantes sin icono propio (p. ej. la búsqueda de Ajustes, com.google.android.settings.intelligence): fuera.
        if (Inicio.instancia != null) pkgs.removeIf(k -> Inicio.instancia.buscar(k) == null);
        if (pkgs.isEmpty()) { rejillaTareas.addView(vacio(Idioma.t("No hay apps recientes", "No recent apps"))); return; }
        int[] p = pantalla();
        int cols = p[0] > p[1] ? 3 : 2, hueco = dp(28);
        // Ancho: caben "cols" columnas a lo ancho y dos tarjetas (cabecera dp(34) + imagen 3:2) a lo alto sobre "Cerrar todo" y el dock.
        int alto = p[1] - barraEstado() - dp(200);
        int ancho = Math.min(dp(420), Math.min((p[0] - dp(64) * 2 - hueco * (cols - 1)) / cols, ((alto - hueco) / 2 - dp(34)) * 3 / 2));
        LinearLayout col = null;
        for (int i = 0; i < pkgs.size(); i++) {
            if (i % 2 == 0) {   // columnas de dos: la más reciente arriba a la izquierda
                col = new LinearLayout(ctx);
                col.setOrientation(LinearLayout.VERTICAL);
                rejillaTareas.addView(col, margen(i == 0 ? 0 : hueco, 0, 0, 0));
            }
            col.addView(tarjetaTarea(pkgs.get(i), ancho), margen(0, i % 2 == 0 ? 0 : hueco, 0, 0));
        }
    }

    View tarjetaTarea(String pkg, int ancho) {
        Inicio.App a = Inicio.instancia == null ? null : Inicio.instancia.buscar(pkg);
        Drawable ic = a != null ? a.icono : iconoPaquete(pkg);
        LinearLayout c = new LinearLayout(ctx);
        c.setOrientation(LinearLayout.VERTICAL);
        LinearLayout cab = fila();
        ImageView i = new ImageView(ctx);
        i.setImageDrawable(ic);
        cab.addView(i, new LinearLayout.LayoutParams(dp(26), dp(26)));
        cab.addView(texto(a != null ? a.nombre : etiqueta(pkg), 14, true, Color.WHITE), margen(dp(10), 0, dp(8), 0, 1));
        cab.addView(botonIcono("ic_close", 32, v -> quitarTarea(pkg, c)));
        c.addView(cab, margen(dp(4), 0, 0, dp(8)));
        FrameLayout marco = new FrameLayout(ctx);
        marco.setBackgroundColor(colorDe(ic));
        ImageView grande = new ImageView(ctx);
        grande.setImageDrawable(ic);
        marco.addView(grande, new FrameLayout.LayoutParams(dp(80), dp(80), Gravity.CENTER));
        ImageView mini = new ImageView(ctx);
        mini.setScaleType(ImageView.ScaleType.CENTER_CROP);
        mini.setTag("mini:" + pkg);
        Bitmap b = miniaturas.get(pkg);
        if (b != null) mini.setImageBitmap(b);
        marco.addView(mini, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        marco.setForeground(fondo(0, BORDE, Fluent.CONTENEDOR));
        Isla.redondear(marco, dp(Fluent.CONTENEDOR));
        marco.setElevation(dp(12));
        c.addView(marco, new LinearLayout.LayoutParams(ancho, ancho * 2 / 3));   // 3:2, como la pantalla
        c.setOnClickListener(v -> {
            marco.animate().scaleX(1.04f).scaleY(1.04f).setDuration(Fluent.RAPIDO).setInterpolator(entrada);
            abrirTarea(pkg);
            cerrar();
        });
        // Deslizar la tarjeta hacia arriba la cierra, como en Recientes de Android y One UI (pedido 19/11); corta, vuelve a su sitio.
        c.setOnTouchListener(new View.OnTouchListener() {
            float x0, y0; boolean tira;
            @Override public boolean onTouch(View v, MotionEvent e) {
                int ac = e.getActionMasked();
                float dx = e.getRawX() - x0, dy = e.getRawY() - y0;   // de pantalla: la tarjeta se mueve con el dedo
                if (ac == MotionEvent.ACTION_DOWN) { x0 = e.getRawX(); y0 = e.getRawY(); tira = false; return false; }
                if (ac == MotionEvent.ACTION_MOVE) {
                    if (!tira && dy < -ViewConfiguration.get(ctx).getScaledTouchSlop() && -dy > Math.abs(dx)) {
                        tira = true;
                        v.getParent().requestDisallowInterceptTouchEvent(true);   // el desplazable de lado no se la lleva
                        v.setPressed(false); v.cancelLongPress();                 // ya no es un toque
                    }
                    if (tira) { v.setTranslationY(Math.min(0f, dy)); v.setAlpha(Math.max(.3f, 1f + dy / Math.max(1, v.getHeight()))); }
                    return tira;
                }
                if (!tira || ac != MotionEvent.ACTION_UP && ac != MotionEvent.ACTION_CANCEL) return false;
                tira = false;
                // un tercio de su alto, o un gesto rápido y corto
                if (ac == MotionEvent.ACTION_UP && (dy < -v.getHeight() / 3f || dy < -dp(30) && e.getEventTime() - e.getDownTime() < 250)) quitarTarea(pkg, v);
                else v.animate().translationY(0f).alpha(1f).setDuration(Fluent.RAPIDO).setInterpolator(entrada);
                return true;
            }
        });
        return c;
    }

    /** Trae la tarea de la app (agente: startActivityFromRecents) o, si no hay agente, la abre de nuevo. */
    void abrirTarea(String pkg) {
        Inicio.App a = Inicio.instancia == null ? null : Inicio.instancia.buscar(pkg);
        if (a != null && Inicio.instancia != null) Inicio.instancia.abrir(a);   // su tarea (agente) o una nueva
        else agente("traer " + pkg, null);
    }

    // ---------- selector de apps: tres dedos a los lados, como Alt+Tab de Windows 11 (F7/plan/selector_apps.md) ----------
    // Una tira centrada de acrílico con las apps de Recientes (icono, nombre y miniatura si el agente ya la dio) y un
    // recuadro del color de acento sobre la elegida. Lo lleva el visor por OrdenPanel: empezar, mover (pasos acumulados),
    // soltar (abre la elegida) y cancelar. Esc, Atrás o tocar fuera también cancelan (cerrar() de la ventana).
    LinearLayout tiraSel;
    final List<String> appsSel = new ArrayList<>();
    boolean selDesdeInicio, selListo, selSoltado;   // selListo: llegó la lista de esta sesión; selSoltado: se soltó antes
    int selPasos;
    volatile int selSesion;   // cada "empezar" es una sesión; las respuestas tardías de otra se tiran (se lee también en el decodificador)
    String pintadoSel;

    void selector(String fase, int pasos) {
        if (fase.equals("empezar")) {
            selDesdeInicio = Inicio.instancia != null && Inicio.instancia.resumida;
            selPasos = 0;
            selSesion++;
            selListo = selSoltado = false;
            if (!"selector".equals(abierto)) alternar("selector");   // refrescar pinta la tira con lo último conocido
            else { Hecho h = hechos.get("selector"); if (h != null && h.refrescar != null) h.refrescar.run(); }   // otro "empezar": se vuelve a pedir
            return;
        }
        if (fase.equals("cancelar")) selSoltado = false;   // también si llega en la espera tras soltar: no se abre nada
        if (!"selector".equals(abierto)) return;   // ya cancelado (Esc, toque) o nunca abierto
        if (fase.equals("mover")) { selPasos = pasos; marcarSel(); return; }
        cerrar();
        if (!fase.equals("soltar")) return;
        if (selListo) { soltarSel(); return; }
        // Soltado antes de que llegue la lista de esta sesión: la provisional puede estar vieja (otra app delante). Se decide
        // al llegar; si el agente tarda (cola con "minis" de hasta 4 s), a los 500 ms con la provisional.
        selSoltado = true;
        int s = selSesion;
        principal.postDelayed(() -> { if (s == selSesion && selSoltado) soltarSel(); }, 500);
    }

    void soltarSel() {
        selSoltado = false;
        int i = Selector.alSoltar(selPasos, appsSel.size(), selDesdeInicio);
        if (i >= 0) abrirTarea(appsSel.get(i));
    }

    void armarSelector() {
        tiraSel = fila();
        tiraSel.setPadding(dp(12), dp(12), dp(12), dp(12));
        android.widget.HorizontalScrollView sv = new android.widget.HorizontalScrollView(ctx);
        sv.setHorizontalScrollBarEnabled(false);
        sv.setBackground(new Vidrio.Placa(sv, dp(Fluent.CONTENEDOR), 0xB31C1C21));
        sv.setElevation(dp(24));
        sv.addView(tiraSel);
        FrameLayout.LayoutParams l = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        l.leftMargin = l.rightMargin = dp(16);
        raiz.addView(sv, l);
        tarjeta = sv;
        salidaY = 0f;
        entrar(sv, 0, .96f, 0, Fluent.RAPIDO);
        armando.refrescar = () -> {
            pintadoSel = null;
            pintarSel(ultimasTareas);   // al instante con lo último conocido; la respuesta del agente lo corrige
            int sesion = selSesion;
            Inicio.peticionAgente(ctx, "tareas", r -> {
                if (sesion != selSesion) return;   // de una sesión anterior: ni lista ni miniaturas
                String t = sinMarca(r.trim());
                ultimasTareas = t;
                selListo = true;
                pintarSel(t);   // también con la ventana ya cerrada: appsSel es la lista con que se decide
                if (selSoltado) soltarSel();
                cargarMiniaturas(t);
                Inicio.peticionAgente(ctx, "minis" + enDisco(t), m -> guardarMiniaturas(m, () -> sesion == selSesion), null);
            }, () -> { if (sesion == selSesion) { selListo = true; if (selSoltado) soltarSel(); } });   // sin agente: la provisional
        };
    }

    void pintarSel(String l) {
        if (l.equals(pintadoSel)) return;   // la misma lista: la tira y su marca ya están
        pintadoSel = l;
        // Como Recientes, sin ayudantes que no están en el cajón; pero la primera, si es la app de delante, se queda (es el hueco 0).
        List<String> todas = paquetes(l), pkgs = new ArrayList<>();
        for (int k = 0; k < todas.size(); k++)
            if (k == 0 && !selDesdeInicio || Inicio.instancia == null || Inicio.instancia.buscar(todas.get(k)) != null) pkgs.add(todas.get(k));
        appsSel.clear();
        appsSel.addAll(pkgs);
        tiraSel.removeAllViews();
        if (pkgs.isEmpty()) { tiraSel.addView(vacio(Idioma.t("No hay apps recientes", "No recent apps"))); return; }
        int[] p = pantalla();
        int ancho = Math.max(dp(120), Math.min(dp(240), (p[0] - dp(64)) / Math.min(pkgs.size(), 5) - dp(16)));
        for (String pkg : pkgs) {
            Drawable ic = iconoPaquete(pkg);
            LinearLayout c = new LinearLayout(ctx);
            c.setOrientation(LinearLayout.VERTICAL);
            c.setPadding(dp(8), dp(8), dp(8), dp(8));
            LinearLayout cab = fila();
            ImageView i = new ImageView(ctx);
            i.setImageDrawable(ic);
            cab.addView(i, new LinearLayout.LayoutParams(dp(20), dp(20)));
            TextView n = texto(etiqueta(pkg), 13, false, Color.WHITE);
            n.setSingleLine(true);
            n.setEllipsize(TextUtils.TruncateAt.END);
            cab.addView(n, margen(dp(8), 0, 0, 0, 1));
            c.addView(cab, new LinearLayout.LayoutParams(ancho, dp(28)));
            FrameLayout marco = new FrameLayout(ctx);
            marco.setBackgroundColor(colorDe(ic));
            ImageView grande = new ImageView(ctx);
            grande.setImageDrawable(ic);
            marco.addView(grande, new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER));
            ImageView mini = new ImageView(ctx);
            mini.setScaleType(ImageView.ScaleType.CENTER_CROP);
            mini.setTag("mini:" + pkg);
            Bitmap b = miniaturas.get(pkg);
            if (b != null) mini.setImageBitmap(b);
            marco.addView(mini, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            Isla.redondear(marco, dp(Fluent.CONTROL));
            c.addView(marco, new LinearLayout.LayoutParams(ancho, ancho * p[1] / Math.max(1, p[0])));   // con la forma de la pantalla
            c.setOnClickListener(v -> { if (!"selector".equals(abierto)) return; cerrar(); abrirTarea(pkg); });   // dedo o clic, como Alt+Tab; no durante la salida
            tiraSel.addView(c);
        }
        marcarSel();
    }

    /** Recuadro de acento (3 dp, como el foco de Alt+Tab) en la elegida, y la tira se desplaza para que se vea. */
    void marcarSel() {
        int m = Selector.marcada(selPasos, appsSel.size(), selDesdeInicio);
        for (int k = 0; k < appsSel.size() && k < tiraSel.getChildCount(); k++) {
            View c = tiraSel.getChildAt(k);
            if (k != m) { c.setBackground(null); continue; }
            GradientDrawable g = new GradientDrawable();
            g.setCornerRadius(dp(Fluent.CONTENEDOR));
            g.setColor(0x14FFFFFF);
            g.setStroke(dp(3), Tema.acento);
            c.setBackground(g);
            c.post(() -> c.requestRectangleOnScreen(new android.graphics.Rect(0, 0, c.getWidth(), c.getHeight()), true));
        }
    }

    void quitarTarea(String pkg, View c) {
        agente("cerrar " + pkg, null);
        miniaturas.remove(pkg);
        fechas.remove(pkg);
        c.animate().alpha(0f).translationYBy(-dp(32)).scaleX(.92f).scaleY(.92f).setDuration(Fluent.RAPIDO).setInterpolator(salida).withLayer().withEndAction(() -> {
            List<String> resto = new ArrayList<>();
            for (String p : ultimasTareas.split(",")) if (!p.endsWith(":" + pkg) && !p.isEmpty()) resto.add(p);
            ultimasTareas = TextUtils.join(",", resto);
            pintarTareas(ultimasTareas);
        });
    }

    void cerrarTodas() {
        agente("cerrar *", null);
        ultimasTareas = "";
        miniaturas.clear();
        fechas.clear();
        if (rejillaTareas != null) rejillaTareas.animate().alpha(0f).translationY(-dp(40)).setDuration(Fluent.RAPIDO).setInterpolator(salida).withLayer();
        principal.postDelayed(this::cerrar, Fluent.RAPIDO + 13);
    }

    /** " paquete,paquete": las miniaturas que ya hay en files/ (el agente no las repite si no cambiaron). */
    String enDisco(String l) {
        StringBuilder r = new StringBuilder();
        for (String pkg : paquetes(l)) if (new File(ctx.getFilesDir(), "mini_" + pkg + ".jpg").exists()) r.append(r.length() == 0 ? " " : ",").append(pkg);
        return r.toString();
    }

    /** Respuesta de "minis": " paquete:jpeg-base64 ..." -> files/mini_<paquete>.jpg (temporal y renombrar), y a la rejilla. */
    /** vigente: se mira antes de cada archivo y antes de pintar (el selector descarta las de una sesión anterior). */
    void guardarMiniaturas(String m, java.util.function.BooleanSupplier vigente) {
        File dir = ctx.getFilesDir();
        decodificador.execute(() -> {
            for (String t : m.trim().split(" ")) {
                if (!vigente.getAsBoolean()) return;
                int k = t.indexOf(':');
                if (k <= 0 || !t.substring(0, k).matches("[A-Za-z0-9_.]+")) continue;   // el nombre del archivo sale de aquí
                File f = new File(dir, "mini_" + t.substring(0, k) + ".jpg"), tmp = new File(dir, f.getName() + ".tmp");
                try (java.io.FileOutputStream o = new java.io.FileOutputStream(tmp)) { o.write(android.util.Base64.decode(t.substring(k + 1), android.util.Base64.NO_WRAP)); }
                catch (Exception e) { tmp.delete(); continue; }
                if (!tmp.renameTo(f)) tmp.delete();
            }
            principal.post(() -> { if (vigente.getAsBoolean()) cargarMiniaturas(ultimasTareas); });
        });
    }

    // Las miniaturas las guarda guardarMiniaturas en files/ (mini_<paquete>.jpg). En la caché solo quedan las apps de la
    // lista y un archivo solo se decodifica si cambió desde la última vez; en un único hilo aparte.
    void cargarMiniaturas(String l) {
        List<String> pkgs = paquetes(l);
        miniaturas.keySet().retainAll(pkgs);
        fechas.keySet().retainAll(pkgs);
        File dir = ctx.getFilesDir();
        decodificador.execute(() -> {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inPreferredConfig = Bitmap.Config.RGB_565;   // la mitad de memoria; una foto de pantalla no lo nota
            for (String pkg : pkgs) {
                File f = new File(dir, "mini_" + pkg + ".jpg");
                long fecha = f.lastModified();   // 0: no existe
                Long vista = fechas.get(pkg);
                if (fecha == 0 || (vista != null && vista == fecha)) continue;
                Bitmap b = BitmapFactory.decodeFile(f.getPath(), o);
                if (b == null) continue;
                principal.post(() -> {
                    if (!paquetes(ultimasTareas).contains(pkg)) return;   // la quitaron mientras tanto
                    miniaturas.put(pkg, b);
                    fechas.put(pkg, fecha);
                    for (ViewGroup g : new ViewGroup[]{rejillaTareas, tiraSel}) {   // Recientes y el selector
                        View v = g == null ? null : g.findViewWithTag("mini:" + pkg);
                        if (v instanceof ImageView) ((ImageView) v).setImageBitmap(b);
                    }
                });
            }
        });
    }

    /** Barra inferior: botón de todas las apps y las apps fijadas del inicio. */
    View dock() {
        LinearLayout d = fila();
        d.setGravity(Gravity.CENTER);
        ImageView todas = botonIcono("ic_apps", 64, v -> alternar("cajon"));
        todas.setBackground(presionable(fondo(0xB31C1C21, BORDE, 32)));
        todas.setPadding(dp(20), dp(20), dp(20), dp(20));
        d.addView(todas, new LinearLayout.LayoutParams(dp(64), dp(64)));
        LinearLayout barra = fila();
        barra.setPadding(dp(10), 0, dp(10), 0);
        barra.setBackground(fondo(0xB31C1C21, BORDE, 32));
        Inicio ini = Inicio.instancia;
        if (ini != null) for (String pkg : ini.dock()) {
            Inicio.App a = ini.buscar(pkg);
            if (a == null) continue;
            ImageView ic = new ImageView(ctx);
            ic.setImageDrawable(a.icono);
            ic.setContentDescription(a.nombre);
            ic.setOnClickListener(v -> { ini.abrir(a); cerrar(); });
            ic.setOnTouchListener((v, e) -> {   // clic derecho = el menú común de la app (Inicio.menuApp)
                if (e.getActionMasked() != MotionEvent.ACTION_DOWN || (e.getButtonState() & MotionEvent.BUTTON_SECONDARY) == 0) return false;
                ini.menuDesde(v, a, e, true);
                return true;
            });
            barra.addView(ic, margen(dp(6), 0, dp(6), 0, 0, dp(48), dp(48)));
        }
        if (barra.getChildCount() > 0) d.addView(barra, margen(dp(12), 0, 0, 0, 0, ViewGroup.LayoutParams.WRAP_CONTENT, dp(64)));
        return d;
    }

    // ---------- piezas ----------

    /** Barra de brillo o volumen de Windows 11: icono, pista fina con acento y pulgar redondo. Sin objetos nuevos al dibujar. */
    static class Deslizador extends View {
        interface Cambio { void a(float v); }
        final Paint pista = new Paint(Paint.ANTI_ALIAS_FLAG), lleno = new Paint(Paint.ANTI_ALIAS_FLAG),
                pulgar = new Paint(Paint.ANTI_ALIAS_FLAG), centro = new Paint(Paint.ANTI_ALIAS_FLAG);
        Drawable icono;
        Runnable alIcono;   // toque en el icono (silenciar); sin él, tocar el icono no hace nada
        boolean enIcono;
        final Cambio cambio;
        final float d;
        float valor;

        Deslizador(Context c, Drawable icono, float inicial, Cambio cambio) {
            super(c);
            this.icono = icono;
            this.cambio = cambio;
            d = c.getResources().getDisplayMetrics().density;
            valor = Math.max(0f, Math.min(1f, inicial));
            pista.setColor(0x4DFFFFFF);
            lleno.setColor(Tema.acento);
            pulgar.setColor(0xFF45454A);
            centro.setColor(Tema.acento);
            // Accesibilidad: control de rango para TalkBack (valor, subir/bajar y "poner a") y flechas del teclado
            setFocusable(true);
            setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override public void onInitializeAccessibilityNodeInfo(View h, android.view.accessibility.AccessibilityNodeInfo n) {
                    super.onInitializeAccessibilityNodeInfo(h, n);
                    n.setClassName("android.widget.SeekBar");
                    n.setRangeInfo(new android.view.accessibility.AccessibilityNodeInfo.RangeInfo(android.view.accessibility.AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_PERCENT, 0f, 100f, valor * 100f));
                    n.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS);
                    n.addAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
                    n.addAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD);
                }
                @Override public boolean performAccessibilityAction(View h, int accion, android.os.Bundle args) {
                    if (accion == android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.getId() && args != null)
                        return mover(args.getFloat(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE) / 100f);
                    if (accion == android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) return mover(valor + 0.05f);
                    if (accion == android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) return mover(valor - 0.05f);
                    return super.performAccessibilityAction(h, accion, args);
                }
            });
        }

        boolean mover(float v) { poner(v); cambio.a(valor); return true; }

        @Override public boolean onKeyDown(int k, android.view.KeyEvent e) {
            if (k == android.view.KeyEvent.KEYCODE_DPAD_RIGHT) return mover(valor + 0.05f);
            if (k == android.view.KeyEvent.KEYCODE_DPAD_LEFT) return mover(valor - 0.05f);
            return super.onKeyDown(k, e);
        }

        void poner(float v) { valor = Math.max(0f, Math.min(1f, v)); invalidate(); }

        float x0() { return 44 * d; }
        float x1() { return getWidth() - 12 * d; }

        @Override protected void onDraw(Canvas c) {
            float my = getHeight() / 2f, a = x0(), b = x1(), x = a + (b - a) * valor, g = 2 * d;
            icono.setBounds(Math.round(4 * d), Math.round(my - 11 * d), Math.round(26 * d), Math.round(my + 11 * d));
            icono.draw(c);
            c.drawRoundRect(a, my - g, b, my + g, g, g, pista);
            c.drawRoundRect(a, my - g, x, my + g, g, g, lleno);
            c.drawCircle(x, my, 10 * d, pulgar);
            c.drawCircle(x, my, 5.5f * d, centro);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int ac = e.getActionMasked();
            if (ac == MotionEvent.ACTION_DOWN) { getParent().requestDisallowInterceptTouchEvent(true); enIcono = e.getX() < 34 * d; }
            // Un toque que empieza en el icono no mueve la barra (antes la bajaba a cero).
            if (enIcono) { if (ac == MotionEvent.ACTION_UP && alIcono != null) { alIcono.run(); invalidate(); } return true; }
            if (ac == MotionEvent.ACTION_DOWN || ac == MotionEvent.ACTION_MOVE || ac == MotionEvent.ACTION_UP) {
                valor = Math.max(0f, Math.min(1f, (e.getX() - x0()) / (x1() - x0())));
                cambio.a(valor);
                invalidate();
            }
            return true;
        }
    }

    /** Sol del brillo (el sistema no trae uno público): círculo y ocho rayos. */
    class Sol extends Drawable {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        Sol() { p.setColor(Color.WHITE); p.setStrokeWidth(dp(1.8f)); p.setStrokeCap(Paint.Cap.ROUND); p.setStyle(Paint.Style.STROKE); }
        @Override public void draw(Canvas c) {
            float cx = getBounds().exactCenterX(), cy = getBounds().exactCenterY(), r = getBounds().width() / 2f;
            c.drawCircle(cx, cy, r * .38f, p);
            for (int i = 0; i < 8; i++) {
                double an = i * Math.PI / 4;
                float co = (float) Math.cos(an), se = (float) Math.sin(an);
                c.drawLine(cx + co * r * .62f, cy + se * r * .62f, cx + co * r * .9f, cy + se * r * .9f, p);
            }
        }
        @Override public void setAlpha(int a) { p.setAlpha(a); }
        @Override public void setColorFilter(android.graphics.ColorFilter f) { p.setColorFilter(f); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    void enviar(PendingIntent pi) {
        try {
            ActivityOptions o = ActivityOptions.makeBasic().setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED);
            pi.send(ctx, 0, null, null, null, null, o.toBundle());
        } catch (PendingIntent.CanceledException e) { Log.w(TAG, "aviso vencido", e); }
    }

    /**
     * Contexto cuyas ventanas nuevas salen con Barra.sinOcultar: los menús (PopupWindow) colgados de la ventana de apps o de la
     * barra. Una ventana hija de una superposición se oculta con Ajustes delante si no lleva su propia marca: WMS mira sus
     * atributos al añadirla (WindowState.setForceHideNonSystemOverlayWindowIfNeeded, android-17.0.0_r1).
     */
    static Context ventanasSinOcultar(Context c) {
        WindowManager real = c.getSystemService(WindowManager.class);
        Object wm = java.lang.reflect.Proxy.newProxyInstance(WindowManager.class.getClassLoader(), new Class<?>[] { WindowManager.class }, (o, m, a) -> {
            if (m.getName().equals("addView") && a[1] instanceof WindowManager.LayoutParams) Barra.sinOcultar((WindowManager.LayoutParams) a[1]);
            try { return m.invoke(real, a); } catch (java.lang.reflect.InvocationTargetException e) { throw e.getCause(); }
        });
        return new android.content.ContextWrapper(c) {
            @Override public Object getSystemService(String n) { return Context.WINDOW_SERVICE.equals(n) ? wm : super.getSystemService(n); }
        };
    }

    /** Diálogo en ventana superpuesta: encima de la barra, de los paneles y de las ventanas del escritorio. */
    static void superponer(AlertDialog d) {
        if (Settings.canDrawOverlays(d.getContext())) {
            WindowManager.LayoutParams lp = d.getWindow().getAttributes();
            lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
            Barra.sinOcultar(lp);   // también sobre Ajustes de Android, como la ventana de apps desde la que se pide
            d.getWindow().setAttributes(lp);
        }
        d.show();
    }

    void abrirAjustes(String accion) {
        cerrar();
        try { ctx.startActivity(new Intent(accion).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
        catch (ActivityNotFoundException e) { ctx.startActivity(new Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
    }

    LinearLayout columna() {
        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        raiz.addView(col, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return col;
    }

    LinearLayout fila() {
        LinearLayout f = new LinearLayout(ctx);
        f.setGravity(Gravity.CENTER_VERTICAL);
        return f;
    }

    TextView texto(CharSequence s, float sp, boolean semi, int color) {
        TextView t = new TextView(ctx);
        t.setText(s);
        estilo(t, sp, semi, color);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    void estilo(TextView t, float sp, boolean semi, int color) {
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if ((semi ? Inicio.semi : Inicio.normal) != null) t.setTypeface(semi ? Inicio.semi : Inicio.normal);
    }

    TextView pastilla(String s) {
        TextView t = texto(s, 14, true, Color.WHITE);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(22), dp(9), dp(22), dp(9));
        t.setBackground(presionable(fondo(0x1FFFFFFF, BORDE, Fluent.CONTROL)));
        return t;
    }

    View vacio(String s) {
        TextView t = texto(s, 14, false, TEXTO2);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(28), 0, dp(28));
        return t;
    }

    ImageView botonIcono(String nombre, int ladoDp, View.OnClickListener al) {
        ImageView b = new ImageView(ctx);
        b.setImageDrawable(icono(nombre, Color.WHITE));
        int m = dp(ladoDp * .26f);
        b.setPadding(m, m, m, m);
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(ladoDp), dp(ladoDp)));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, fondo(Color.WHITE, 0, ladoDp / 2)));
        b.setOnClickListener(al);
        return b;
    }

    Drawable presionable(Drawable fondo) { return new RippleDrawable(ColorStateList.valueOf(0x26FFFFFF), fondo, null); }

    GradientDrawable fondo(int color, int borde, int radioDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radioDp));
        if (borde != 0) g.setStroke(dp(1), borde);
        return g;
    }

    /** Iconos Fluent propios (res/drawable/fl_<nombre>, MIT); si falta, los del propio Android (framework-res, también los ocultos como ic_qs_airplane), en el color pedido. */
    Drawable icono(String nombre, int color) {
        int id = ctx.getResources().getIdentifier("fl_" + nombre, "drawable", ctx.getPackageName());
        if (id == 0) id = Resources.getSystem().getIdentifier(nombre, "drawable", "android");
        Drawable d = ctx.getDrawable(id != 0 ? id : android.R.drawable.ic_menu_help).mutate();
        d.setTint(color);
        return d;
    }

    Drawable iconoPaquete(String pkg) {
        Inicio.App a = Inicio.instancia == null ? null : Inicio.instancia.buscar(pkg);
        if (a != null) return a.icono;
        try { return ctx.getPackageManager().getApplicationIcon(pkg); }
        catch (PackageManager.NameNotFoundException e) { return icono("sym_def_app_icon", Color.WHITE); }
    }

    String etiqueta(String pkg) {
        Inicio.App a = Inicio.instancia == null ? null : Inicio.instancia.buscar(pkg);
        if (a != null) return a.nombre;
        try { return ctx.getPackageManager().getApplicationLabel(ctx.getPackageManager().getApplicationInfo(pkg, 0)).toString(); }
        catch (PackageManager.NameNotFoundException e) { return pkg; }
    }

    /** Color medio del icono, oscurecido: fondo de la tarjeta mientras no hay miniatura. */
    static int colorDe(Drawable ic) {
        if (!(ic instanceof BitmapDrawable)) return 0xFF1E1E22;
        int c = Bitmap.createScaledBitmap(((BitmapDrawable) ic).getBitmap(), 1, 1, true).getPixel(0, 0);
        return Color.rgb(Color.red(c) * 28 / 100 + 18, Color.green(c) * 28 / 100 + 18, Color.blue(c) * 28 / 100 + 24);   // oscuro: el icono resalta
    }

    int barraEstado() {
        int id = ctx.getResources().getIdentifier("status_bar_height", "dimen", "android");
        return id > 0 ? ctx.getResources().getDimensionPixelSize(id) : dp(24);
    }

    int[] pantalla() {
        android.graphics.Rect r = wm.getCurrentWindowMetrics().getBounds();
        return new int[]{r.width(), r.height()};
    }

    LinearLayout.LayoutParams lleno(int arriba) { return margen(0, arriba, 0, 0, 0, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT); }
    LinearLayout.LayoutParams peso() { return margen(0, 0, 0, 0, 1); }
    LinearLayout.LayoutParams margen(int i, int a, int d, int b) { return margen(i, a, d, b, 0); }
    LinearLayout.LayoutParams margen(int i, int a, int d, int b, float peso) {
        return margen(i, a, d, b, peso, peso > 0 ? 0 : ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }
    LinearLayout.LayoutParams margen(int i, int a, int d, int b, float peso, int ancho, int alto) {
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(ancho, alto, peso);
        l.setMargins(i, a, d, b);
        return l;
    }

    int dp(float v) { return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f); }
}
