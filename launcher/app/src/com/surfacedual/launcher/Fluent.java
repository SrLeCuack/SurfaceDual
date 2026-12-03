package com.surfacedual.launcher;

import android.animation.ValueAnimator;
import android.util.Property;
import android.view.View;
import android.view.animation.PathInterpolator;

/** Movimiento y geometría de Windows 11 en un solo sitio. Curvas y duraciones de Fluent 2: decelerateMax, accelerateMin, 150 y 200 ms.
 *  Con (0,0,0,1), (1,0,1,1), 167/250 ms y un muelle de 24 rad/s el cajón tardaba 208 ms en llegar al 90 % (antes 133) y, al cerrar,
 *  150 ms en llegar a la mitad (antes 117): se sentía torpe (A/B del 2/12, F7/plan/fluidez_lineas.md).
 *  La Bandeja de Windows (Bandeja.Fluent) sigue a propósito con 167/250 y (0,0,0,1).
 *  Radios en dp (1 dp = 2 px en esta pantalla): 8 contenedores y hojas, 4 controles. */
final class Fluent {
    static final int MICRO = 83, RAPIDO = 150, NORMAL = 200;
    static final int CONTENEDOR = 8, CONTROL = 4;
    static final PathInterpolator ENTRADA = new PathInterpolator(.1f, .9f, .2f, 1f), SALIDA = new PathInterpolator(.8f, 0f, .78f, 1f);

    /** "Reducir movimiento": el ajuste de Android (escala de animaciones 0) o "Efectos de animación" de Windows, que manda el visor (Tema). */
    static boolean mueve() { return ValueAnimator.areAnimatorsEnabled() && Tema.mueve; }

    // ---- Muelle con velocidad (WWDC18 803: amortiguación y respuesta; al soltar, sigue con la velocidad del dedo) ----
    /** Frecuencia natural (rad/s): con amortiguación 1 llega al 90 % en ~65 ms, como ENTRADA en NORMAL. */
    static final float OMEGA = 60f;
    /** La cortina al soltar el dedo recorre cientos de px: uno más blando para que la velocidad del dedo no dé un salto. */
    static final float OMEGA_DEDO = 24f;
    private static final java.util.WeakHashMap<View, ValueAnimator> VIVOS = new java.util.WeakHashMap<>();

    /** Posición en t segundos de x'' = -w²(x-d) - 2·z·w·x', desde x0 con velocidad v0 (solución cerrada, sin integrar cuadro a cuadro). */
    static float posicion(float x0, float v0, float d, float w, float z, float t) {
        float a = x0 - d;
        if (z >= 1f) return d + (a + (v0 + w * a) * t) * (float) Math.exp(-w * t);
        float wd = w * (float) Math.sqrt(1 - z * z), e = (float) Math.exp(-z * w * t);
        return d + e * (a * (float) Math.cos(wd * t) + (v0 + z * w * a) / wd * (float) Math.sin(wd * t));
    }

    /** Hasta cuándo seguir: el último instante (de 8 en 8 ms) en que aún está a más de 0,5 px del destino, con la velocidad inicial incluida; tope 600 ms. */
    static long asentar(float x0, float v0, float d, float w, float z) {
        long fin = 8;
        for (long ms = 8; ms < 600; ms += 8) if (Math.abs(posicion(x0, v0, d, w, z, ms / 1000f) - d) > 0.5f) fin = ms + 8;
        return fin;
    }

    /** Lleva una propiedad de la vista a destino con un muelle. Interrumpible: parar(v) o un muelle nuevo sobre la misma vista cortan el anterior
     *  donde está. Sin cuadros tras asentarse. Sin animaciones (Reducir movimiento): salta al destino. */
    static void muelle(View v, Property<View, Float> p, float destino, float velocidad, float amortiguacion, Runnable fin) { muelle(v, p, destino, velocidad, amortiguacion, OMEGA, fin); }

    static void muelle(View v, Property<View, Float> p, float destino, float velocidad, float amortiguacion, float w, Runnable fin) {
        parar(v); v.animate().cancel();
        final float x0 = p.get(v);
        if (!mueve() || x0 == destino && velocidad == 0f) { p.set(v, destino); if (fin != null) fin.run(); return; }
        final long ms = Math.max(1, asentar(x0, velocidad, destino, w, amortiguacion));
        ValueAnimator va = ValueAnimator.ofFloat(0f, ms / 1000f);
        va.setDuration(ms);
        va.setInterpolator(null);   // tiempo lineal: la curva la pone la fórmula
        va.addUpdateListener(a -> p.set(v, posicion(x0, velocidad, destino, w, amortiguacion, (float) a.getAnimatedValue())));
        va.addListener(new android.animation.AnimatorListenerAdapter() {
            boolean cancelado;
            @Override public void onAnimationCancel(android.animation.Animator a) { cancelado = true; }
            @Override public void onAnimationEnd(android.animation.Animator a) {
                if (VIVOS.get(v) == va) VIVOS.remove(v);
                if (cancelado) return;
                p.set(v, destino);
                if (fin != null) fin.run();
            }
        });
        VIVOS.put(v, va);
        va.start();
    }

    static void parar(View v) { ValueAnimator va = VIVOS.remove(v); if (va != null) va.cancel(); }

    // Autocomprobación (con -ea): empieza donde dice, asienta, con mucha velocidad desde el destino sigue más allá de 100 ms y al 90 % llega antes de 70 ms.
    static { assert Math.abs(posicion(10f, 0f, 0f, OMEGA, 1f, 0f) - 10f) < 1e-3f && Math.abs(posicion(10f, 0f, 0f, OMEGA, 1f, 0.6f)) < 0.5f
            && asentar(0f, 6000f, 0f, OMEGA, 1f) > 100 && asentar(96f, 0f, 0f, OMEGA, 1f) <= 200 && posicion(10f, 0f, 0f, OMEGA, 1f, 0.07f) < 1f; }
}
