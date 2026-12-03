package com.surfacedual.launcher;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

/** Acento y "Reducir movimiento" de Windows. El visor manda por 4445 "tema <claro|oscuro> <RRGGBB> <1|0>" al conectar y cuando Windows los cambia
 *  (VisorVM.LineaTema). Se guardan para el siguiente arranque. El acento se pinta al crear las vistas: si cambia con el proceso vivo se relanza el
 *  launcher una vez (como con el idioma, como mucho uno por minuto; un cambio aplazado se aplica al cumplirse el minuto). El movimiento se aplica al instante.
 *  shortcut: el launcher no tiene paleta clara (todo es cristal oscuro sobre el fondo), así que "claro" se guarda pero no se pinta: el visor manda siempre
 *  la variante de acento legible sobre oscuro. Paleta clara completa = pendiente (F7/plan/ipad_windows11_implementacion.md). */
final class Tema {
    static final int ACENTO_BASE = 0xFF60CDFF;
    static volatile int acento = ACENTO_BASE;
    static volatile boolean claro, mueve = true;
    private static boolean cargado, pendiente;
    private static float escalaSistema = 1f;

    /** Antes de desbloquear el usuario (Direct Boot) las preferencias no existen: se queda con lo de siempre y se reintenta en el siguiente onCreate. */
    static synchronized void cargar(Context c) {
        if (cargado || !c.getSystemService(android.os.UserManager.class).isUserUnlocked()) return;
        cargado = true;
        SharedPreferences p = c.getSharedPreferences("tema", Context.MODE_PRIVATE);
        acento = p.getInt("acento", ACENTO_BASE);
        claro = p.getBoolean("claro", false);
        try { escalaSistema = (Float) ValueAnimator.class.getMethod("getDurationScale").invoke(null); } catch (ReflectiveOperationException | RuntimeException e) { escalaSistema = 1f; }
        aplicarMovimiento(p.getBoolean("mueve", true));
    }

    /** Reducir movimiento de Windows = animaciones a cero en todo el proceso (también los animate() sueltos); con él quitado, la escala del sistema. */
    private static void aplicarMovimiento(boolean m) {
        mueve = m;
        try { ValueAnimator.class.getMethod("setDurationScale", float.class).invoke(null, m ? escalaSistema : 0f); }   // oculta en el SDK: si el sistema la bloquea, solo los muelles lo respetan
        catch (ReflectiveOperationException | RuntimeException e) { android.util.Log.w("tema", "sin escala global de animaciones: " + e); }
    }

    /** Línea del visor (viene de la red: se valida entera). */
    static synchronized void delVisor(Context c, String l) {
        if (!l.matches("tema (claro|oscuro) [0-9A-Fa-f]{6} [01]")) return;
        cargar(c);
        if (!cargado) return;
        String[] t = l.split(" ");
        boolean nClaro = t[1].equals("claro");
        int nAcento = 0xFF000000 | Integer.parseInt(t[2], 16);
        aplicarMovimiento(t[3].equals("1"));
        boolean cambio = nAcento != acento;   // el tema claro no se pinta: no justifica relanzar
        SharedPreferences p = c.getSharedPreferences("tema", Context.MODE_PRIVATE);
        p.edit().putInt("acento", nAcento).putBoolean("claro", nClaro).putBoolean("mueve", mueve).commit();
        if (!cambio || pendiente) return;
        pendiente = true;
        long espera = Math.max(0, 60000 - (System.currentTimeMillis() - p.getLong("relanzado", 0)));
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            p.edit().putLong("relanzado", System.currentTimeMillis()).commit();
            android.os.Process.killProcess(android.os.Process.myPid());
        }, espera);
    }
}
