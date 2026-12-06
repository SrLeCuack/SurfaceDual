package com.surfacedual.launcher;

import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

/**
 * Barra de tareas del modo escritorio, como la de Windows 11 (F7/plan/modo_escritorio_diseno.md §3 D3 y § "Implementación:
 * launcher"). Centrados: Inicio (ventana de apps), ancladas y abiertas (punto = abierta, raya de acento = enfocada). A la
 * derecha: red y batería (ajustes rápidos "qs") y hora y fecha (panel "calendario" con los avisos debajo).
 * Solo existe con el modo puesto: lo dice el agente (OrdenPanel --es escritorio on|off; al arrancar el inicio,
 * persist.sys.surfacedual.escritorio). Fuera del modo no hay ventana ni receptores. Sin sondeo: reloj con TIME_TICK,
 * batería con ACTION_BATTERY_CHANGED y red con el callback de ConnectivityManager, registrados solo mientras la barra existe.
 * Abiertas: "tareas" del agente al mostrarse, al entrar el puntero en la barra, tras cada acción propia y cuando el agente
 * las difunde (OrdenPanel --es tareas).
 * 1.1.2 (F7/plan/escritorio_112_tandaBE.md): vista previa al pasar el ratón por una abierta, "Archivos" anclado una vez el primero.
 */
final class Barra {
    static final String TAG = "barra";
    static final int FONDO = 0xF2202020;   // casi opaco y sin desenfoque en vivo (batería, §3 D3); también la vista previa y Snap
    static final int ALTO = 48;   // dp, como Windows 11; lo que hoy tapa de una ventana maximizada (§13 T1, respaldo sin reserva)
    static volatile boolean activa;
    static Barra yo;
    static int anuncios;   // anuncios del agente recibidos (OrdenPanel): una respuesta de "estado" pedida antes ya no manda

    /** Pone o quita el modo según lo que anuncia el agente (en el hilo principal: OrdenPanel y respuestas del agente). */
    static void modo(Context c, boolean on) {
        if (on && yo == null) { Barra b = new Barra(c.getApplicationContext()); if (b.poner()) { yo = b; b.pedirTareas(); } }
        else if (!on && yo != null) { yo.quitar(); yo = null; Snap.ocultar(); }
        boolean ahora = yo != null;   // sin ventana (sin permiso de superposición) el launcher sigue como fuera del modo: el dock no se esconde
        if (ahora == activa) return;
        activa = ahora;
        if (Paneles.yo != null) Paneles.yo.olvidar();   // ajustes rápidos y ventana de apps se rehacen en el sitio de este modo
        if (Inicio.instancia != null) Inicio.instancia.mostrar();   // el dock del inicio sobra con la barra (y quedaría debajo)
    }

    /** Lista de tareas que difunde el agente ("id:paquete[:1],..."). */
    static void delAgente(String tareas) { if (yo != null) { yo.gen++; yo.tareas(tareas); } }

    final Context ctx;
    final Paneles p;
    final SharedPreferences prefs;
    FrameLayout raiz;
    WindowManager.LayoutParams lp;
    LinearLayout centro;
    ImageView red;
    final Pila pila = new Pila();
    View bateria;
    TextView hora, fecha;
    String tareas = "", pintado;
    boolean pintando;
    List<String> orden = new java.util.ArrayList<>();
    long pedido;
    int gen;   // cada petición o difusión de tareas: una respuesta más vieja que la última no se pinta
    final Runnable luego = this::pedirTareas;

    Barra(Context c) {
        ctx = c;
        p = Paneles.de(c);
        prefs = c.getSharedPreferences("barra", Context.MODE_PRIVATE);
    }

    // ---------- ventana ----------

    boolean poner() {
        if (!Settings.canDrawOverlays(ctx)) return false;
        Context v = p.ctx;
        raiz = new FrameLayout(v) {
            @Override public boolean dispatchHoverEvent(MotionEvent e) {
                if (e.getActionMasked() == MotionEvent.ACTION_HOVER_ENTER) pedirTareas();   // el puntero llega a la barra: abiertas al día
                return super.dispatchHoverEvent(e);
            }
        };
        raiz.setBackgroundColor(FONDO);
        View borde = new View(v);
        borde.setBackgroundColor(0x14FFFFFF);
        raiz.addView(borde, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1, Gravity.TOP));

        centro = new LinearLayout(v);
        centro.setGravity(Gravity.CENTER_VERTICAL);
        Boton inicio = boton(x -> p.alternar("apps"), null);
        ImageView logo = new ImageView(v);
        logo.setImageDrawable(new Paneles.Logo(Tema.acento));
        inicio.addView(logo, new FrameLayout.LayoutParams(p.dp(20), p.dp(20), Gravity.CENTER));
        inicio.setTooltipText(Idioma.t("Inicio", "Start"));
        inicio.setContentDescription(Idioma.t("Inicio", "Start"));
        centro.addView(inicio, new LinearLayout.LayoutParams(p.dp(44), p.dp(40)));
        // Centrado como Windows 11; con muchas apps se desplaza en vez de meterse bajo la bandeja (margen simétrico para ella).
        android.widget.HorizontalScrollView desliza = new android.widget.HorizontalScrollView(v);
        desliza.setHorizontalScrollBarEnabled(false);
        desliza.addView(centro, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        FrameLayout.LayoutParams lc = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER);
        lc.leftMargin = lc.rightMargin = p.dp(200);
        raiz.addView(desliza, lc);

        LinearLayout derecha = new LinearLayout(v);
        derecha.setGravity(Gravity.CENTER_VERTICAL);
        Boton bandeja = boton(x -> p.alternar("qs"), null);
        LinearLayout iconos = new LinearLayout(v);
        iconos.setGravity(Gravity.CENTER_VERTICAL);
        red = new ImageView(v);
        iconos.addView(red, new LinearLayout.LayoutParams(p.dp(16), p.dp(16)));
        ImageView pilaV = new ImageView(v);
        pilaV.setImageDrawable(pila);
        bateria = pilaV;
        iconos.addView(pilaV, p.margen(p.dp(10), 0, 0, 0, 0, p.dp(22), p.dp(16)));
        bandeja.addView(iconos, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        bandeja.setPadding(p.dp(10), 0, p.dp(10), 0);
        derecha.addView(bandeja, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, p.dp(40)));
        Boton reloj = boton(x -> p.alternar("calendario"), null);
        LinearLayout textos = new LinearLayout(v);
        textos.setOrientation(LinearLayout.VERTICAL);
        textos.setGravity(Gravity.END);
        hora = p.texto("", 12, false, Color.WHITE);
        fecha = p.texto("", 12, false, Color.WHITE);
        textos.addView(hora);
        textos.addView(fecha);
        reloj.addView(textos, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        reloj.setPadding(p.dp(10), 0, p.dp(10), 0);
        derecha.addView(reloj, p.margen(p.dp(2), 0, 0, 0, 0, ViewGroup.LayoutParams.WRAP_CONTENT, p.dp(40)));
        FrameLayout.LayoutParams ld = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END);
        ld.rightMargin = p.dp(8);
        raiz.addView(derecha, ld);

        lp = new WindowManager.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, p.dp(ALTO),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.BOTTOM;
        lp.setFitInsetsTypes(0);
        // Si gana la sonda "recorte" (§14.1), la franja de abajo es un recorte de pantalla: la barra tiene que poder dibujarse en él.
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        lp.setTitle("SurfaceDual barra");
        sinOcultar(lp);
        try { p.wm.addView(raiz, lp); } catch (RuntimeException e) { Log.w(TAG, "sin ventana", e); return false; }

        escuchar();
        pintar();
        raiz.setTranslationY(p.dp(ALTO));
        raiz.animate().translationY(0f).setDuration(Fluent.RAPIDO).setInterpolator(Fluent.ENTRADA);
        return true;
    }

    /** Ajustes de Android (HIDE_NON_SYSTEM_OVERLAY_WINDOWS) ocultaba la barra con él abierto (la S7 "inconclusa", medido 5/12).
     *  Superposición "de sistema" (API oculta): solo vale con la appop SYSTEM_APPLICATION_OVERLAY en allow, que pone el agente. */
    static void sinOcultar(WindowManager.LayoutParams lp) {
        try { lp.getClass().getMethod("setSystemApplicationOverlay", boolean.class).invoke(lp, true); }
        catch (ReflectiveOperationException | RuntimeException e) { Log.w(TAG, "superposición de sistema: " + e); }
    }

    void quitar() {
        Paneles.HILO.removeCallbacks(luego);
        Paneles.HILO.removeCallbacks(arriba);
        quitarPrevia();
        for (BroadcastReceiver r : new BroadcastReceiver[] { alReloj, alaPila }) try { ctx.unregisterReceiver(r); } catch (IllegalArgumentException ignored) { }
        try { ctx.getSystemService(ConnectivityManager.class).unregisterNetworkCallback(alaRed); } catch (RuntimeException ignored) { }
        View r = raiz;
        r.animate().cancel();
        r.animate().translationY(p.dp(ALTO)).setDuration(Fluent.RAPIDO).setInterpolator(Fluent.SALIDA)
                .withEndAction(() -> { try { p.wm.removeViewImmediate(r); } catch (IllegalArgumentException ignored) { } });
    }

    /** Los paneles hechos después que la barra quedarían encima y su velo la taparía: se vuelve a poner arriba (Paneles.hecho).
     *  Una sola vez por tanda (precalentar hace varios paneles seguidos). */
    void alFrente() { Paneles.HILO.removeCallbacks(arriba); Paneles.HILO.post(arriba); }

    final Runnable arriba = this::subir;

    void subir() {
        if (yo != this || !raiz.isAttachedToWindow()) return;
        quitarPrevia();   // cuelga de la ventana de la barra, que se quita y se vuelve a poner
        try { p.wm.removeViewImmediate(raiz); p.wm.addView(raiz, lp); } catch (RuntimeException e) { Log.w(TAG, "al frente", e); }
        sinEncima(raiz);   // quitada bajo el puntero no recibe HOVER_EXIT
    }

    static void sinEncima(View v) {
        if (v instanceof Boton) { ((Boton) v).encima = false; ((Boton) v).pintar(); }
        if (v instanceof ViewGroup) for (int k = 0; k < ((ViewGroup) v).getChildCount(); k++) sinEncima(((ViewGroup) v).getChildAt(k));
    }

    // ---------- reloj, batería y red (eventos del sistema, solo mientras existe) ----------

    final BroadcastReceiver alReloj = new BroadcastReceiver() { @Override public void onReceive(Context c, Intent i) { reloj(); } };

    final BroadcastReceiver alaPila = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            int nivel = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), escala = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int estado = i.getIntExtra(BatteryManager.EXTRA_STATUS, 0), enchufe = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            pila.nivel = nivel < 0 || escala <= 0 ? -1 : nivel * 100 / escala;
            pila.carga = enchufe != 0 || estado == BatteryManager.BATTERY_STATUS_CHARGING;   // enchufada cuenta como cargando: medido en la VM status 4 (sin cargar) con AC
            pila.invalidateSelf();
            String s = Idioma.t("Batería: ", "Battery: ") + (pila.nivel < 0 ? "?" : pila.nivel + " %") + (pila.carga ? Idioma.t(" (cargando)", " (charging)") : "");
            bateria.setContentDescription(s);
            ayudaBandeja();
        }
    };

    final ConnectivityManager.NetworkCallback alaRed = new ConnectivityManager.NetworkCallback() {
        @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities nc) { ponerRed(nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)); }   // en HILO (registrado con él)
        @Override public void onLost(Network n) { ponerRed(false); }
    };

    void escuchar() {
        IntentFilter f = new IntentFilter(Intent.ACTION_TIME_TICK);
        f.addAction(Intent.ACTION_TIME_CHANGED);
        f.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        ctx.registerReceiver(alReloj, f, Context.RECEIVER_NOT_EXPORTED);
        reloj();
        ctx.registerReceiver(alaPila, new IntentFilter(Intent.ACTION_BATTERY_CHANGED), Context.RECEIVER_NOT_EXPORTED);   // pegajoso: llega al momento con el último estado
        ponerRed(false);
        try { ctx.getSystemService(ConnectivityManager.class).registerDefaultNetworkCallback(alaRed, Paneles.HILO); }
        catch (RuntimeException e) { Log.w(TAG, "red", e); }
    }

    void reloj() {
        String[] r = Anclas.reloj(System.currentTimeMillis(), TimeZone.getDefault(), android.text.format.DateFormat.is24HourFormat(ctx), Idioma.t("es", "en").equals("es"));
        hora.setText(r[0]);
        fecha.setText(r[1]);
        ((View) hora.getParent().getParent()).setContentDescription(r[0] + ", " + r[1]);
    }

    void ponerRed(boolean internet) {
        red.setImageDrawable(p.icono(internet ? "ic_wifi_signal_4" : "ic_wifi_signal_0", internet ? Color.WHITE : 0x8AFFFFFF));
        String s = internet ? Idioma.t("Conectado a Internet", "Connected to the Internet") : Idioma.t("Sin Internet", "No Internet");
        red.setContentDescription(s);
        ayudaBandeja();
    }

    /** Una sola ayuda para red y batería, en el botón, como Windows: con ayuda propia cada icono se quedaba el toque (View con TOOLTIP
     *  consume onTouchEvent) y el clic encima de ellos no abría los ajustes rápidos (dueño, 5/12). */
    void ayudaBandeja() {
        CharSequence r = red.getContentDescription(), b = bateria.getContentDescription();
        ((View) red.getParent().getParent()).setTooltipText(r == null ? b : b == null ? r : r + "\n" + b);
    }

    /** Pila horizontal de Windows 11: contorno, relleno según la carga (rojo al 10 % sin cargar) y rayo al cargar. */
    static final class Pila extends Drawable {
        int nivel = -1; boolean carga;
        final Paint t = new Paint(Paint.ANTI_ALIAS_FLAG);
        @Override public void draw(Canvas c) {
            android.graphics.Rect r = getBounds();
            float w = r.width(), h = r.height(), s = Math.max(1f, h * .09f), alto = h * .56f, y = r.top + (h - alto) / 2;
            RectF cuerpo = new RectF(r.left + s / 2, y, r.right - w * .1f, y + alto);
            t.setColor(Color.WHITE);
            t.setStyle(Paint.Style.STROKE); t.setStrokeWidth(s);
            c.drawRoundRect(cuerpo, alto * .2f, alto * .2f, t);
            t.setStyle(Paint.Style.FILL);
            c.drawRoundRect(new RectF(cuerpo.right + s, y + alto * .3f, r.right, y + alto * .7f), s, s, t);
            if (nivel >= 0) {
                float m = s * 1.6f, ancho = (cuerpo.width() - 2 * m) * Math.min(100, nivel) / 100f;
                t.setColor(nivel <= 10 && !carga ? 0xFFFF99A4 : Color.WHITE);
                c.drawRoundRect(new RectF(cuerpo.left + m, cuerpo.top + m, cuerpo.left + m + ancho, cuerpo.bottom - m), s * .6f, s * .6f, t);
            }
            if (carga) {   // rayo oscuro sobre el relleno
                float cx = cuerpo.centerX(), cy = cuerpo.centerY(), k = alto * .42f;
                Path b = new Path();
                b.moveTo(cx + k * .25f, cy - k); b.lineTo(cx - k * .45f, cy + k * .12f); b.lineTo(cx, cy + k * .12f);
                b.lineTo(cx - k * .25f, cy + k); b.lineTo(cx + k * .45f, cy - k * .12f); b.lineTo(cx, cy - k * .12f); b.close();
                t.setColor(0xFF202020);
                c.drawPath(b, t);
            }
        }
        @Override public void setAlpha(int a) { t.setAlpha(a); }
        @Override public void setColorFilter(android.graphics.ColorFilter f) { t.setColorFilter(f); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    // ---------- apps: ancladas y abiertas ----------

    static List<String> ancladas(Context c) {
        SharedPreferences pr = c.getSharedPreferences("barra", Context.MODE_PRIVATE);
        String s = pr.getString("ancladas", null);
        if (s != null && pr.getBoolean("explorador", false)) return Anclas.leer(s);
        List<String> l = s != null ? Anclas.leer(s) : new java.util.ArrayList<>();
        if (s == null) {   // la primera vez, las del dock del inicio (en escritorio el dock se esconde: la barra lo sustituye)
            Inicio ini = Inicio.instancia;
            if (ini == null) return l;
            for (String pkg : ini.dock()) { Inicio.App a = ini.buscar(pkg); if (a != null) l.add(a.comp.flattenToShortString()); }
        }
        // Explorador de archivos (DocumentsUI, "Archivos"), el primero y una sola vez: también a quien ya tenía ancladas, y
        // desanclado no vuelve (punto 8). Medido S3: MAIN + APP_FILES = com.google.android.documentsui/...LauncherActivity.
        // shortcut: con varios exploradores se ancla el primero que dé Android; la imagen solo trae DocumentsUI (S3). Si se instalan otros, preferir DocumentsUI.
        List<android.content.pm.ResolveInfo> q = c.getPackageManager().queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_FILES), 0);
        if (!q.isEmpty()) l = conExplorador(l, new ComponentName(q.get(0).activityInfo.packageName, q.get(0).activityInfo.name).flattenToShortString());
        pr.edit().putString("ancladas", String.join("\n", l)).putBoolean("explorador", true).apply();
        return l;
    }

    /** El explorador el primero; si ya estaba (por paquete), se mueve allí en vez de repetirse. */
    static List<String> conExplorador(List<String> ancladas, String comp) {
        List<String> l = new java.util.ArrayList<>(ancladas);
        l.removeIf(x -> Anclas.paquete(x).equals(Anclas.paquete(comp)));
        l.add(0, comp);
        return l;
    }

    static boolean anclada(Context c, String pkg) { return Anclas.contiene(ancladas(c), pkg); }

    /** Anclar o desanclar (clic derecho en la barra, en la ventana de apps o menú del cajón). */
    static void alternarAncla(Context c, String pkg, ComponentName comp) {
        List<String> l = Anclas.alternar(ancladas(c), comp != null ? comp.flattenToShortString() : pkg);
        c.getSharedPreferences("barra", Context.MODE_PRIVATE).edit().putString("ancladas", String.join("\n", l)).apply();
        if (yo != null) yo.pintar();
    }

    void tareas(String t) {
        if (!t.matches("([0-9]+:[A-Za-z0-9_.]+(:[01])?(,[0-9]+:[A-Za-z0-9_.]+(:[01])?)*)?")) return;   // viene del agente: se valida igual
        tareas = t;
        orden = Anclas.abiertas(orden, t);
        pintar();
    }

    void pedirTareas() {
        if (yo != this) return;   // barra ya quitada (respuesta tardía del agente)
        long ahora = SystemClock.uptimeMillis();
        if (ahora - pedido < 500) return;   // varias causas a la vez (entrar el puntero + acción): una sola petición
        pedido = ahora;
        int g = ++gen;
        Inicio.peticionAgente(ctx, "tareas", r -> { if (yo == this && gen == g) tareas(r.trim()); }, null);
    }

    /** Tras abrir, traer o cerrar algo: una sola petición cuando el sistema ya lo hizo (no es sondeo: una vez por acción). */
    void despues() { if (yo != this) return; Paneles.HILO.removeCallbacks(luego); Paneles.HILO.postDelayed(luego, 800); }

    void pintar() {
        Inicio ini = Inicio.instancia;
        List<Anclas.Icono> l = Anclas.barra(ancladas(ctx), orden, tareas);
        // Anclada ya desinstalada, o el fondo del escritorio de SystemUI (DesktopWallpaperActivity: el icono verde al abrir una ventana; dueño, 5/12).
        // Solo SystemUI: una ventana de otra app sin icono en el cajón (abierta desde un enlace) sigue en la barra para poder volver a ella (Codex r3).
        l.removeIf(i -> i.paquete.equals("com.android.systemui") || i.tarea < 0 && ini != null && ini.buscar(i.paquete) == null);
        String clave = l.toString();
        if (clave.equals(pintado)) return;
        pintado = clave;
        Map<String, Boton> antes = new HashMap<>();
        for (int k = 1; k < centro.getChildCount(); k++) { Boton b = (Boton) centro.getChildAt(k); antes.put(b.icono.paquete, b); }
        pintando = true;   // quitar y volver a poner un botón le manda un HOVER_EXIT falso (el puntero sigue encima)
        centro.removeViews(1, centro.getChildCount() - 1);
        for (Anclas.Icono i : l) {
            Boton b = antes.remove(i.paquete);
            boolean nuevo = b == null;
            if (nuevo) b = botonApp(i.paquete);
            b.icono = i;
            centro.addView(b, new LinearLayout.LayoutParams(p.dp(44), p.dp(40)));
            marcar(b, nuevo);
            if (b == previaDe && i.tarea < 0) quitarPrevia();   // se cerró la app de la vista previa
            if (nuevo && Fluent.mueve()) {
                b.setAlpha(0f); b.setScaleX(.6f); b.setScaleY(.6f);
                b.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(Fluent.RAPIDO).setInterpolator(Fluent.ENTRADA);
            }
        }
        pintando = false;
        if (previaDe != null && previaDe.getParent() == null) quitarPrevia();   // su botón ya no está
    }

    Boton botonApp(String pkg) {
        Boton[] b = new Boton[1];
        b[0] = boton(x -> clic(b[0].icono), (x, e) -> menuApp(b[0], b[0].icono, e));
        ImageView iv = new ImageView(p.ctx);
        iv.setImageDrawable(copia(p.iconoPaquete(pkg)));
        b[0].addView(iv, new FrameLayout.LayoutParams(p.dp(24), p.dp(24), Gravity.CENTER));
        View punto = new View(p.ctx);
        punto.setBackground(p.fondo(Color.WHITE, 0, 2));
        FrameLayout.LayoutParams lpp = new FrameLayout.LayoutParams(p.dp(16), p.dp(3), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        lpp.bottomMargin = p.dp(1);
        b[0].addView(punto, lpp);
        b[0].punto = punto;
        String n = p.etiqueta(pkg);
        b[0].setContentDescription(n);
        return b[0];
    }

    /** Fin del arrastre de una anclada: queda delante de la primera anclada cuyo centro está a la derecha del puntero. */
    void soltar(Boton b, float x) {
        String antes = null;
        int[] xy = new int[2];
        for (int k = 1; k < centro.getChildCount() && antes == null; k++) {
            Boton o = (Boton) centro.getChildAt(k);
            o.getLocationOnScreen(xy);
            if (o != b && o.icono.comp != null && x < xy[0] + o.getWidth() / 2f) antes = o.icono.paquete;
        }
        ctx.getSharedPreferences("barra", Context.MODE_PRIVATE).edit().putString("ancladas", String.join("\n", Anclas.mover(ancladas(ctx), b.icono.paquete, antes))).apply();
        pintar();
    }

    /** Copia: el Drawable del inicio no puede tener dos tamaños. */
    static Drawable copia(Drawable d) { Drawable.ConstantState cs = d.getConstantState(); return cs != null ? cs.newDrawable() : d; }

    /** Indicador de Windows 11: punto gris = abierta, raya de acento más larga = enfocada (con un poco de fondo). */
    void marcar(Boton b, boolean ya) {
        Anclas.Icono i = b.icono;
        float escala = i.enfocada ? 1f : .375f, alfa = i.tarea < 0 ? 0f : 1f;
        ((GradientDrawable) b.punto.getBackground()).setColor(i.enfocada ? Tema.acento : 0x99FFFFFF);
        b.base = i.enfocada ? 150 : 0;
        b.setTooltipText(i.tarea < 0 ? b.getContentDescription() : null);   // abierta: su nombre ya sale en la vista previa
        b.pintar();
        if (ya || !Fluent.mueve()) { b.punto.setScaleX(escala); b.punto.setAlpha(alfa); return; }
        b.punto.animate().scaleX(escala).alpha(alfa).setDuration(Fluent.RAPIDO).setInterpolator(Fluent.ENTRADA);
    }

    void clic(Anclas.Icono i) {
        quitarPrevia();
        p.cerrar();   // un panel abierto (ventana de apps, qs...) no se queda delante de la app
        if (i.tarea < 0) { abrir(i); return; }
        // Enfocada: minimizar (orden del agente §4). Si no: traerla (la de Recientes).
        // shortcut: sin la marca ":1" del agente en "tareas" ninguna sale enfocada (clic = traer) y "minimizar" sin respuesta no hace nada; cuando el agente los dé, ya funciona.
        if (i.enfocada) Inicio.peticionAgente(ctx, "minimizar " + i.tarea, r -> despues(), null);
        else Inicio.peticionAgente(ctx, "traer " + i.paquete, r -> despues(), () -> { if (yo == this) abrir(i); });
    }

    void abrir(Anclas.Icono i) {
        Inicio ini = Inicio.instancia;
        Inicio.App a = ini == null ? null : ini.buscar(i.paquete);
        ComponentName cn = i.comp != null && i.comp.contains("/") ? ComponentName.unflattenFromString(i.comp) : a != null ? a.comp : null;
        Intent it = cn != null ? new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(cn) : ctx.getPackageManager().getLaunchIntentForPackage(i.paquete);
        try {
            if (it == null) throw new ActivityNotFoundException();
            ctx.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED));   // con el escritorio activo abre en ventana (§13 T2)
            despues();
        } catch (ActivityNotFoundException | SecurityException e) {
            Toast.makeText(ctx, Idioma.t("No se pudo abrir ", "Couldn't open ") + p.etiqueta(i.paquete), Toast.LENGTH_SHORT).show();
        }
    }

    /** Clic derecho o mantener: el mismo menú que mantener pulsada una app en el inicio (Inicio.menuApp), junto al cursor. */
    void menuApp(View ancla, Anclas.Icono i, MotionEvent e) {
        quitarPrevia();
        Inicio ini = Inicio.instancia;
        Inicio.App a = ini == null ? null : ini.buscar(i.paquete);
        if (a != null) { ini.menuDesde(ancla, a, e, true); return; }
        if (i.tarea < 0) return;
        // Tarea de una app sin icono en el cajón (no hay menú del inicio para ella): solo "Cerrar ventana".
        android.widget.PopupMenu m = new android.widget.PopupMenu(Paneles.ventanasSinOcultar(p.ctx), ancla);   // visible con Ajustes delante, como la barra
        m.getMenu().add(Idioma.t("Cerrar ventana", "Close window")).setOnMenuItemClickListener(x -> {
            Inicio.peticionAgente(ctx, "cerrar " + i.paquete, r -> despues(), null);
            return true;
        });
        m.show();
    }

    boolean abierta(String pkg) { return Anclas.tareas(tareas).containsKey(pkg); }

    static String textoAncla(boolean anclada) {
        return anclada ? Idioma.t("Desanclar de la barra de tareas", "Unpin from taskbar") : Idioma.t("Anclar a la barra de tareas", "Pin to taskbar");
    }

    // ---------- vista previa al pasar el ratón por una app abierta (punto 7) ----------

    android.widget.PopupWindow previa;
    Boton previaDe, sobre;   // la de la vista previa y la que tiene el puntero encima
    ImageView previaImg;
    long minisPedidas;
    final Runnable mostrar = this::mostrarPrevia, ocultar = this::quitarPrevia;

    /** El puntero entra o sale de un botón de app: a los 400 ms la vista previa (como Windows); con una ya abierta cambia al
     *  momento. Al salir se espera un poco: el puntero puede ir del botón a la vista previa. */
    void sobreApp(Boton b) {
        if (!b.encima && b != sobre) return;   // al pasar de un botón a otro Android manda la entrada del nuevo antes que la salida del viejo
        Paneles.HILO.removeCallbacks(mostrar);
        Paneles.HILO.removeCallbacks(ocultar);
        sobre = b.encima ? b : null;
        if (sobre == null) Paneles.HILO.postDelayed(ocultar, 300);
        else if (b.icono.tarea < 0) quitarPrevia();   // solo las abiertas
        else Paneles.HILO.postDelayed(mostrar, previa != null ? 0 : 400);
    }

    void mostrarPrevia() {
        Boton b = sobre;
        if (b == null || b == previaDe || yo != this || !b.isAttachedToWindow() || b.icono.tarea < 0) return;
        quitarPrevia();
        String pkg = b.icono.paquete;
        LinearLayout t = new LinearLayout(Paneles.ventanasSinOcultar(p.ctx)) {   // PopupWindow toma su WindowManager de aquí: visible con Ajustes delante
            @Override public boolean dispatchHoverEvent(MotionEvent e) {   // aquí no cuenta pasar a la ✕ (un hijo): solo entrar y salir de la tarjeta
                if (e.getActionMasked() == MotionEvent.ACTION_HOVER_ENTER) Paneles.HILO.removeCallbacks(ocultar);
                else if (e.getActionMasked() == MotionEvent.ACTION_HOVER_EXIT) Paneles.HILO.postDelayed(ocultar, 300);
                return super.dispatchHoverEvent(e);
            }
        };
        t.setOrientation(LinearLayout.VERTICAL);
        t.setPadding(p.dp(8), p.dp(4), p.dp(4), p.dp(8));
        t.setBackground(p.fondo(FONDO, Paneles.BORDE, Fluent.CONTENEDOR));
        LinearLayout cab = new LinearLayout(p.ctx);
        cab.setGravity(Gravity.CENTER_VERTICAL);
        Drawable icono = p.iconoPaquete(pkg);
        ImageView ic = new ImageView(p.ctx);
        ic.setImageDrawable(copia(icono));
        cab.addView(ic, new LinearLayout.LayoutParams(p.dp(16), p.dp(16)));
        TextView n = p.texto(p.etiqueta(pkg), 12, false, Color.WHITE);
        n.setSingleLine(true);
        n.setEllipsize(android.text.TextUtils.TruncateAt.END);
        n.setMaxWidth(p.dp(176));   // nombre largo: "…", la tarjeta no pasa del ancho de la miniatura
        cab.addView(n, p.margen(p.dp(8), 0, 0, 0, 1));
        Boton cerrar = boton(x -> { quitarPrevia(); Inicio.peticionAgente(ctx, "cerrar " + pkg, r -> despues(), null); }, null);
        ImageView xi = new ImageView(p.ctx);
        xi.setImageDrawable(p.icono("ic_close", Color.WHITE));
        cerrar.addView(xi, new FrameLayout.LayoutParams(p.dp(14), p.dp(14), Gravity.CENTER));
        cerrar.setTooltipText(Idioma.t("Cerrar ventana", "Close window"));
        cerrar.setContentDescription(Idioma.t("Cerrar ventana", "Close window"));
        cab.addView(cerrar, new LinearLayout.LayoutParams(p.dp(32), p.dp(32)));
        t.addView(cab);
        FrameLayout marco = new FrameLayout(p.ctx);
        marco.setBackgroundColor(Paneles.colorDe(icono));   // mientras no hay miniatura (o la app no deja: FLAG_SECURE)
        ImageView grande = new ImageView(p.ctx);
        grande.setImageDrawable(copia(icono));
        marco.addView(grande, new FrameLayout.LayoutParams(p.dp(48), p.dp(48), Gravity.CENTER));
        ImageView mini = new ImageView(p.ctx);
        mini.setScaleType(ImageView.ScaleType.CENTER_CROP);
        android.graphics.Bitmap bm = Paneles.miniaturas.get(pkg);
        if (bm != null) mini.setImageBitmap(bm);
        marco.addView(mini, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        Isla.redondear(marco, p.dp(Fluent.CONTROL));
        t.addView(marco, p.margen(0, p.dp(2), p.dp(4), 0, 0, p.dp(224), p.dp(149)));   // 3:2, como la pantalla
        t.setOnClickListener(x -> clic(b.icono));   // clic en la vista previa = clic en el botón (traer o minimizar)
        t.setContentDescription(p.etiqueta(pkg));

        android.widget.PopupWindow w = new android.widget.PopupWindow(t, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, false);
        w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        w.setElevation(p.dp(12));
        w.setAnimationStyle(android.R.style.Animation_Toast);   // aparece y se va con un fundido, como en Windows
        w.setIsLaidOutInScreen(true);   // coordenadas de pantalla aunque cuelgue de la barra
        t.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
        int[] o = new int[2], r = new int[2];
        b.getLocationOnScreen(o);
        raiz.getLocationOnScreen(r);
        int ancho = t.getMeasuredWidth(), x = o[0] + b.getWidth() / 2 - ancho / 2;
        x = Math.max(p.dp(8), Math.min(x, raiz.getWidth() - ancho - p.dp(8)));
        try { w.showAtLocation(b, Gravity.NO_GRAVITY, x, r[1] - t.getMeasuredHeight() - p.dp(8)); }
        catch (RuntimeException e) { Log.w(TAG, "vista previa", e); return; }
        previa = w; previaDe = b; previaImg = mini;
        if (bm == null) leerMini(pkg);
        long ahora = SystemClock.uptimeMillis();
        if (ahora - minisPedidas < 2000) return;   // "minis" tarda ~1,6 s y comparte la cola del agente (S6): no en cada paso del puntero
        minisPedidas = ahora;
        Inicio.peticionAgente(ctx, "minis" + p.enDisco(Paneles.sinMarca(tareas)), m -> {
            if (m.trim().isEmpty()) return;   // ninguna cambió
            p.guardarMiniaturas(m, () -> true);   // a disco y a Recientes
            if (previaDe != null) leerMini(previaDe.icono.paquete);   // el decodificador es de un hilo: lee después de escribir
        }, null);
    }

    /** La miniatura guardada en disco (Paneles.guardarMiniaturas), fuera del hilo principal. */
    void leerMini(String pkg) {
        java.io.File f = new java.io.File(ctx.getFilesDir(), "mini_" + pkg + ".jpg");
        Paneles.decodificador.execute(() -> {
            android.graphics.BitmapFactory.Options op = new android.graphics.BitmapFactory.Options();
            op.inPreferredConfig = android.graphics.Bitmap.Config.RGB_565;
            op.inSampleSize = 2;   // 864 px -> 432, de sobra para 224 dp
            android.graphics.Bitmap bm = android.graphics.BitmapFactory.decodeFile(f.getPath(), op);
            if (bm != null) Paneles.HILO.post(() -> { if (previaDe != null && previaDe.icono.paquete.equals(pkg)) previaImg.setImageBitmap(bm); });
        });
    }

    void quitarPrevia() {
        Paneles.HILO.removeCallbacks(mostrar);
        Paneles.HILO.removeCallbacks(ocultar);
        if (previa != null) previa.dismiss();
        previa = null; previaDe = null; previaImg = null;
    }

    // ---------- botones ----------

    /** Botón de la barra: fondo suave con el ratón encima (y fijo si es la enfocada), encoge un poco al pulsar como en
     *  Windows 11; clic derecho o mantener pulsado = menú. */
    static final class Boton extends FrameLayout {
        final GradientDrawable fondo;
        int base;
        boolean encima;
        Anclas.Icono icono;
        View punto;
        Boton(Context c, GradientDrawable f) { super(c); fondo = f; setBackground(f); pintar(); }
        void pintar() { fondo.setAlpha(encima ? 255 : base); }
    }

    /** menu: (vista, evento del clic derecho o null al mantener pulsado). */
    Boton boton(View.OnClickListener clic, java.util.function.BiConsumer<View, MotionEvent> menu) {
        Boton b = new Boton(p.ctx, p.fondo(0x14FFFFFF, 0, Fluent.CONTROL));
        b.setOnHoverListener((v, e) -> {
            if (pintando) return false;
            if (e.getActionMasked() == MotionEvent.ACTION_HOVER_ENTER || e.getActionMasked() == MotionEvent.ACTION_HOVER_EXIT) {
                b.encima = e.getActionMasked() == MotionEvent.ACTION_HOVER_ENTER;
                b.pintar();
                if (b.icono != null) sobreApp(b);   // botón de una app: vista previa si está abierta
            }
            return false;
        });
        b.setOnClickListener(clic);
        float[] x0 = {0, 0, 0};   // x al bajar; 1 = arrastrando; 1 = con ratón (con el dedo la barra se desliza como antes: Codex r1)
        b.setOnTouchListener((v, e) -> {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN && (e.getButtonState() & MotionEvent.BUTTON_SECONDARY) != 0) {   // clic derecho
                x0[1] = 0; x0[2] = 0;   // el resto de este clic no es del izquierdo
                if (menu != null) menu.accept(v, e);
                return true;
            }
            if (a == MotionEvent.ACTION_DOWN) {
                x0[0] = e.getRawX(); x0[1] = 0; x0[2] = e.isFromSource(android.view.InputDevice.SOURCE_MOUSE) && e.isButtonPressed(MotionEvent.BUTTON_PRIMARY) ? 1 : 0;   // solo el botón izquierdo arrastra (Codex r2)
                if (x0[2] == 1 && b.icono != null && b.icono.comp != null) v.getParent().requestDisallowInterceptTouchEvent(true);   // anclada: el HorizontalScrollView no se lleva el arrastre (cortaba a 16 px)
                b.setLongClickable(menu != null && !e.isFromSource(android.view.InputDevice.SOURCE_MOUSE));   // con ratón, mantener no abre el menú (Windows): arrastra
                v.animate().scaleX(.9f).scaleY(.9f).setDuration(Fluent.MICRO);
                if (x0[2] == 1) return true;   // ratón: el gesto es nuestro. View armaría el "mantener" por la ayuda (tooltip) aunque no sea long-clickable y, con un arrastre lento, abría el menú al soltar (fallo E7)
            } else if (a == MotionEvent.ACTION_MOVE && x0[2] == 1 && b.icono != null && b.icono.comp != null) {   // anclada: se arrastra por la barra (dueño, 5/12/2026)
                float dx = e.getRawX() - x0[0];
                if (x0[1] == 0 && Math.abs(dx) > android.view.ViewConfiguration.get(p.ctx).getScaledTouchSlop()) { x0[1] = 1; v.cancelLongPress(); quitarPrevia(); }
                if (x0[1] == 1) { v.setTranslationX(dx); return true; }
            } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                v.animate().scaleX(1f).scaleY(1f).setDuration(Fluent.MICRO);
                if (x0[1] == 1) {   // sin clic al soltar
                    x0[1] = 0; v.setTranslationX(0); v.setPressed(false);
                    if (a == MotionEvent.ACTION_UP) soltar((Boton) v, e.getRawX());
                    return true;
                }
                if (x0[2] == 1) {   // clic de ratón sin arrastre: al soltar dentro, como un botón de Windows
                    if (a == MotionEvent.ACTION_UP && e.getX() >= 0 && e.getY() >= 0 && e.getX() < v.getWidth() && e.getY() < v.getHeight()) v.performClick();
                    return true;
                }
            }
            return x0[2] == 1;
        });
        if (menu != null) b.setOnLongClickListener(v -> { menu.accept(v, null); return true; });
        return b;
    }

    public static void main(String[] x) {   // java -ea -cp "build_tandaBE/clases;android.jar" com.surfacedual.launcher.Barra
        if (!conExplorador(List.of("a/.A", "b/.B"), "f/.F").equals(List.of("f/.F", "a/.A", "b/.B"))) throw new AssertionError("explorador el primero");
        if (!conExplorador(List.of("a/.A", "f/.Vieja"), "f/.F").equals(List.of("f/.F", "a/.A"))) throw new AssertionError("ya anclado: se mueve, sin repetirse");
        if (!conExplorador(List.of(), "f/.F").equals(List.of("f/.F"))) throw new AssertionError("sin ancladas");
        System.out.println("Barra OK");
    }
}
