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
 */
final class Barra {
    static final String TAG = "barra";
    static final int ALTO = 48;   // dp, como Windows 11; lo que hoy tapa de una ventana maximizada (§13 T1, respaldo sin reserva)
    static volatile boolean activa;
    static Barra yo;
    static int anuncios;   // anuncios del agente recibidos (OrdenPanel): una respuesta de "estado" pedida antes ya no manda

    /** Pone o quita el modo según lo que anuncia el agente (en el hilo principal: OrdenPanel y respuestas del agente). */
    static void modo(Context c, boolean on) {
        if (on && yo == null) { Barra b = new Barra(c.getApplicationContext()); if (b.poner()) { yo = b; b.pedirTareas(); } }
        else if (!on && yo != null) { yo.quitar(); yo = null; }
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
        raiz.setBackgroundColor(0xF2202020);   // casi opaca y sin desenfoque en vivo (batería, §3 D3)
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
        try { p.wm.addView(raiz, lp); } catch (RuntimeException e) { Log.w(TAG, "sin ventana", e); return false; }

        escuchar();
        pintar();
        raiz.setTranslationY(p.dp(ALTO));
        raiz.animate().translationY(0f).setDuration(Fluent.RAPIDO).setInterpolator(Fluent.ENTRADA);
        return true;
    }

    void quitar() {
        Paneles.HILO.removeCallbacks(luego);
        Paneles.HILO.removeCallbacks(arriba);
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
            bateria.setTooltipText(s);
            bateria.setContentDescription(s);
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
        red.setTooltipText(s);
        red.setContentDescription(s);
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
        if (s != null) return Anclas.leer(s);
        // La primera vez, las del dock del inicio (en escritorio el dock se esconde: la barra lo sustituye).
        List<String> l = new java.util.ArrayList<>();
        Inicio ini = Inicio.instancia;
        if (ini == null) return l;
        for (String pkg : ini.dock()) { Inicio.App a = ini.buscar(pkg); if (a != null) l.add(a.comp.flattenToShortString()); }
        pr.edit().putString("ancladas", String.join("\n", l)).apply();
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
        l.removeIf(i -> i.tarea < 0 && ini != null && ini.buscar(i.paquete) == null);   // anclada ya desinstalada
        String clave = l.toString();
        if (clave.equals(pintado)) return;
        pintado = clave;
        Map<String, Boton> antes = new HashMap<>();
        for (int k = 1; k < centro.getChildCount(); k++) { Boton b = (Boton) centro.getChildAt(k); antes.put(b.icono.paquete, b); }
        centro.removeViews(1, centro.getChildCount() - 1);
        for (Anclas.Icono i : l) {
            Boton b = antes.remove(i.paquete);
            boolean nuevo = b == null;
            if (nuevo) b = botonApp(i.paquete);
            b.icono = i;
            centro.addView(b, new LinearLayout.LayoutParams(p.dp(44), p.dp(40)));
            marcar(b, nuevo);
            if (nuevo && Fluent.mueve()) {
                b.setAlpha(0f); b.setScaleX(.6f); b.setScaleY(.6f);
                b.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(Fluent.RAPIDO).setInterpolator(Fluent.ENTRADA);
            }
        }
    }

    Boton botonApp(String pkg) {
        Boton[] b = new Boton[1];
        b[0] = boton(x -> clic(b[0].icono), (x, e) -> menuApp(b[0], b[0].icono, e));
        Drawable ic = p.iconoPaquete(pkg);
        Drawable.ConstantState cs = ic.getConstantState();   // copia: el Drawable del inicio no puede tener dos tamaños
        ImageView iv = new ImageView(p.ctx);
        iv.setImageDrawable(cs != null ? cs.newDrawable() : ic);
        b[0].addView(iv, new FrameLayout.LayoutParams(p.dp(24), p.dp(24), Gravity.CENTER));
        View punto = new View(p.ctx);
        punto.setBackground(p.fondo(Color.WHITE, 0, 2));
        FrameLayout.LayoutParams lpp = new FrameLayout.LayoutParams(p.dp(16), p.dp(3), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        lpp.bottomMargin = p.dp(1);
        b[0].addView(punto, lpp);
        b[0].punto = punto;
        String n = p.etiqueta(pkg);
        b[0].setTooltipText(n);
        b[0].setContentDescription(n);
        return b[0];
    }

    /** Indicador de Windows 11: punto gris = abierta, raya de acento más larga = enfocada (con un poco de fondo). */
    void marcar(Boton b, boolean ya) {
        Anclas.Icono i = b.icono;
        float escala = i.enfocada ? 1f : .375f, alfa = i.tarea < 0 ? 0f : 1f;
        ((GradientDrawable) b.punto.getBackground()).setColor(i.enfocada ? Tema.acento : 0x99FFFFFF);
        b.base = i.enfocada ? 150 : 0;
        b.pintar();
        if (ya || !Fluent.mueve()) { b.punto.setScaleX(escala); b.punto.setAlpha(alfa); return; }
        b.punto.animate().scaleX(escala).alpha(alfa).setDuration(Fluent.RAPIDO).setInterpolator(Fluent.ENTRADA);
    }

    void clic(Anclas.Icono i) {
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
        Inicio ini = Inicio.instancia;
        Inicio.App a = ini == null ? null : ini.buscar(i.paquete);
        if (a != null) { ini.menuDesde(ancla, a, e, true); return; }
        if (i.tarea < 0) return;
        // Tarea de una app sin icono en el cajón (no hay menú del inicio para ella): solo "Cerrar ventana".
        android.widget.PopupMenu m = new android.widget.PopupMenu(p.ctx, ancla);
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
            if (e.getActionMasked() == MotionEvent.ACTION_HOVER_ENTER || e.getActionMasked() == MotionEvent.ACTION_HOVER_EXIT) {
                b.encima = e.getActionMasked() == MotionEvent.ACTION_HOVER_ENTER;
                b.pintar();
            }
            return false;
        });
        b.setOnClickListener(clic);
        b.setOnTouchListener((v, e) -> {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN && (e.getButtonState() & MotionEvent.BUTTON_SECONDARY) != 0) {   // clic derecho
                if (menu != null) menu.accept(v, e);
                return true;
            }
            if (a == MotionEvent.ACTION_DOWN) v.animate().scaleX(.9f).scaleY(.9f).setDuration(Fluent.MICRO);
            else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) v.animate().scaleX(1f).scaleY(1f).setDuration(Fluent.MICRO);
            return false;
        });
        if (menu != null) b.setOnLongClickListener(v -> { menu.accept(v, null); return true; });
        return b;
    }
}
