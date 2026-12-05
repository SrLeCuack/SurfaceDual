package com.surfacedual.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;

/**
 * Diseños de acoplamiento de Windows 11 (Snap Layouts, F7/plan/escritorio_112_diseno.md §6 y escritorio_112_tandaBE.md):
 * panel arriba al centro con 2 mitades, 2/3 + 1/3, 1/2 + 2 cuartos y 4 cuartos. Lo maneja el agente (OrdenPanel --es snap,
 * x,y en px de la pantalla): "mostrar,<taskId>[,clic]" | "mover,x,y" | "soltar,x,y" | "ocultar".
 * Arrastrando una ventana (sin ",clic") el panel no se toca: "mover" ilumina la zona y "soltar" coloca. Con Win+Z (",clic") se
 * toca: clic en una zona coloca; clic fuera o Esc cierra. Colocar = "colocar <taskId> <l> <t> <r> <b>" al agente (con
 * espacios, tanda C), dentro del área útil (sin la barra de estado ni la de tareas). Solo existe mientras se ve.
 * Autotest: java -ea -cp build_tandaBE/clases com.surfacedual.launcher.Snap
 */
final class Snap {
    static final String TAG = "snap";
    static final int PAD = 12, CAJA_W = 88, CAJA_H = 56, ENTRE = 12, HUECO = 2, ARRIBA = 32;   // dp; ARRIBA: bajo la franja de 24 dp de WMShell (soltar ahí maximiza)
    /** Zonas de cada diseño, en fracciones del área útil {izquierda, arriba, derecha, abajo}. */
    static final float[][][] DISENOS = {
            { { 0, 0, .5f, 1 }, { .5f, 0, 1, 1 } },
            { { 0, 0, 2 / 3f, 1 }, { 2 / 3f, 0, 1, 1 } },
            { { 0, 0, .5f, 1 }, { .5f, 0, 1, .5f }, { .5f, .5f, 1, 1 } },
            { { 0, 0, .5f, .5f }, { .5f, 0, 1, .5f }, { 0, .5f, .5f, 1 }, { .5f, .5f, 1, 1 } },
    };

    /** Zona z del diseño d en px del panel: los diseños van en fila y cada zona deja un hueco alrededor (0 = sin hueco). */
    static float[] caja(int d, int z, float pad, float ancho, float alto, float entre, float hueco) {
        float[] f = DISENOS[d][z];
        float x = pad + d * (ancho + entre);
        return new float[] { x + f[0] * ancho + hueco, pad + f[1] * alto + hueco, x + f[2] * ancho - hueco, pad + f[3] * alto - hueco };
    }

    /** {diseño, zona} bajo el punto (px del panel), o null. Sin hueco: soltar entre dos zonas de un diseño no se pierde. */
    static int[] zona(float x, float y, float pad, float ancho, float alto, float entre) {
        for (int d = 0; d < DISENOS.length; d++) for (int z = 0; z < DISENOS[d].length; z++) {
            float[] c = caja(d, z, pad, ancho, alto, entre, 0);
            if (x >= c[0] && x < c[2] && y >= c[1] && y < c[3]) return new int[] { d, z };
        }
        return null;
    }

    /** La zona en px de la pantalla dentro del área útil (l,t)-(r,b). */
    static int[] rect(float[] z, int l, int t, int r, int b) {
        int w = r - l, h = b - t;
        return new int[] { l + Math.round(z[0] * w), t + Math.round(z[1] * h), l + Math.round(z[2] * w), t + Math.round(z[3] * h) };
    }

    static Snap yo;

    /** Orden del agente, ya validada en OrdenPanel. En el hilo principal. */
    static void orden(Context c, String o) {
        String[] a = o.split(",");
        if (a[0].equals("mostrar")) {
            ocultar();
            if (!Barra.activa) return;   // solo en modo escritorio
            Snap s = new Snap(Paneles.de(c), Integer.parseInt(a[1]), a.length == 3);
            if (s.poner()) { yo = s; s.caduca(); }
        } else if (yo == null || a[0].equals("ocultar")) ocultar();
        else {
            yo.caduca();
            yo.elegir(yo.bajo(Integer.parseInt(a[1]), Integer.parseInt(a[2])));
            if (a[0].equals("soltar")) { yo.colocar(); ocultar(); }
        }
    }

    static final Runnable caducar = Snap::ocultar;

    /** Arrastrando, sin "soltar" ni "ocultar" (el agente se reinició a mitad) el panel no se toca ni se cierra: se va solo a los 10 s sin órdenes. */
    void caduca() { Paneles.HILO.removeCallbacks(caducar); if (!clic) Paneles.HILO.postDelayed(caducar, 10000); }

    static void ocultar() {
        Paneles.HILO.removeCallbacks(caducar);
        Snap s = yo;
        yo = null;
        if (s == null) return;
        View v = s.vista;
        v.animate().cancel();
        v.animate().alpha(0f).setDuration(Fluent.MICRO).withEndAction(() -> { try { s.p.wm.removeViewImmediate(v); } catch (IllegalArgumentException ignored) { } });
    }

    final Paneles p;
    final int tarea;
    final boolean clic;
    final Paint pincel = new Paint(Paint.ANTI_ALIAS_FLAG);
    final View vista;
    int[] sel;   // {diseño, zona} iluminada, o null
    float x0;   // borde izquierdo del panel en la pantalla (centrado)

    Snap(Paneles p, int tarea, boolean clic) {
        this.p = p;
        this.tarea = tarea;
        this.clic = clic;
        vista = new View(p.ctx) {
            @Override protected void onDraw(Canvas c) { pintar(c); }
            @Override public boolean onHoverEvent(MotionEvent e) { if (yo == Snap.this) elegir(zonaVista(e.getX(), e.getY())); return true; }
            @Override public boolean onTouchEvent(MotionEvent e) {
                if (yo != Snap.this) return true;   // ya cerrándose (fundido): no coloca
                int ac = e.getActionMasked();
                if (ac == MotionEvent.ACTION_OUTSIDE) { if (yo == Snap.this) ocultar(); return true; }
                elegir(zonaVista(e.getX(), e.getY()));
                if (ac == MotionEvent.ACTION_UP) { colocar(); if (yo == Snap.this) ocultar(); }
                return true;
            }
            @Override public boolean dispatchKeyEvent(KeyEvent e) {
                if (e.getKeyCode() == KeyEvent.KEYCODE_ESCAPE || e.getKeyCode() == KeyEvent.KEYCODE_BACK) { if (yo == Snap.this) ocultar(); return true; }
                return super.dispatchKeyEvent(e);
            }
        };
        vista.setBackground(p.fondo(Barra.FONDO, 0x14FFFFFF, Fluent.CONTENEDOR));
        vista.setContentDescription(Idioma.t("Diseños de acoplamiento", "Snap layouts"));
    }

    boolean poner() {
        int fl = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;
        // Arrastrando, el ratón sigue siendo de la ventana que se arrastra; con Win+Z el panel se toca y toma el teclado (Esc).
        fl |= clic ? WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                : WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        int ancho = p.dp(2 * PAD + 4 * CAJA_W + 3 * ENTRE);
        x0 = (p.wm.getMaximumWindowMetrics().getBounds().width() - ancho) / 2f;
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(ancho, p.dp(2 * PAD + CAJA_H),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, fl, PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        lp.y = p.dp(ARRIBA);
        lp.setFitInsetsTypes(0);
        lp.setTitle("SurfaceDual snap");
        Barra.sinOcultar(lp);
        try { p.wm.addView(vista, lp); } catch (RuntimeException e) { Log.w(TAG, "sin ventana", e); return false; }
        if (Fluent.mueve()) {   // solo fundido: un desplazamiento movería las zonas respecto a lo que calcula bajo()
            vista.setAlpha(0f);
            vista.animate().alpha(1f).setDuration(Fluent.RAPIDO).setInterpolator(Fluent.ENTRADA);
        }
        return true;
    }

    int[] zonaVista(float x, float y) { return zona(x, y, p.dp(PAD), p.dp(CAJA_W), p.dp(CAJA_H), p.dp(ENTRE)); }

    /** Desde la posición pedida a la ventana, no getLocationOnScreen: el primer "mover" llega antes del primer layout y durante la entrada. */
    int[] bajo(int x, int y) { return zonaVista(x - x0, y - p.dp(ARRIBA)); }

    void elegir(int[] z) {
        if (java.util.Arrays.equals(z, sel)) return;
        sel = z;
        vista.invalidate();
    }

    void pintar(Canvas c) {
        float k = p.dp(Fluent.CONTROL);
        for (int d = 0; d < DISENOS.length; d++) for (int z = 0; z < DISENOS[d].length; z++) {
            float[] b = caja(d, z, p.dp(PAD), p.dp(CAJA_W), p.dp(CAJA_H), p.dp(ENTRE), p.dp(HUECO));
            pincel.setColor(sel != null && sel[0] == d && sel[1] == z ? Tema.acento : 0x40FFFFFF);
            c.drawRoundRect(b[0], b[1], b[2], b[3], k, k, pincel);
        }
    }

    void colocar() {
        if (sel == null) return;
        android.view.WindowMetrics m = p.wm.getMaximumWindowMetrics();   // no los insets de la vista: un "soltar" puede llegar antes del primer layout
        Rect pant = m.getBounds();
        int arriba = m.getWindowInsets().getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top;
        int[] r = rect(DISENOS[sel[0]][sel[1]], 0, arriba, pant.width(), pant.height() - (Barra.activa ? p.dp(Barra.ALTO) : 0));
        Inicio.peticionAgente(p.ctx, "colocar " + tarea + " " + r[0] + " " + r[1] + " " + r[2] + " " + r[3],
                x -> Inicio.refrescarBarra(), () -> Log.w(TAG, "colocar " + tarea + ": el agente no lo hizo"));
    }

    public static void main(String[] x) {
        check(java.util.Arrays.equals(rect(DISENOS[0][0], 0, 48, 2880, 1824), new int[] { 0, 48, 1440, 1824 }), "mitad izquierda");
        check(java.util.Arrays.equals(rect(DISENOS[1][1], 0, 48, 2880, 1824), new int[] { 1920, 48, 2880, 1824 }), "tercio derecho");
        check(java.util.Arrays.equals(rect(DISENOS[3][3], 0, 48, 2880, 1824), new int[] { 1440, 936, 2880, 1824 }), "cuarto abajo a la derecha");
        for (float[][] d : DISENOS) {   // cada diseño cubre el área entera sin solaparse
            float area = 0;
            for (float[] z : d) area += (z[2] - z[0]) * (z[3] - z[1]);
            check(Math.abs(area - 1) < 1e-4, "un diseño cubre toda el área");
        }
        float pad = 24, w = 176, h = 112, e = 24;
        check(zona(pad + 1, pad + 1, pad, w, h, e)[0] == 0 && zona(pad + 1, pad + 1, pad, w, h, e)[1] == 0, "esquina del primero");
        check(zona(pad + w + e / 2, pad + 5, pad, w, h, e) == null, "entre dos diseños: nada");
        check(zona(pad + 2 * (w + e) + w * .75f, pad + h * .75f, pad, w, h, e)[1] == 2, "1/2 + 2 cuartos: el de abajo");
        check(zona(pad + 3 * (w + e) + 1, pad + h - 1, pad, w, h, e)[1] == 2, "4 cuartos: abajo a la izquierda");
        check(zona(pad + 4 * (w + e), pad + 5, pad, w, h, e) == null && zona(5, 5, pad, w, h, e) == null, "fuera del panel");
        float[] c = caja(0, 0, pad, w, h, e, 4);
        check(c[0] == pad + 4 && c[2] == pad + w / 2 - 4, "hueco al pintar");
        System.out.println("Snap OK");
    }
    static void check(boolean ok, String m) { if (!ok) throw new AssertionError(m); }
}
