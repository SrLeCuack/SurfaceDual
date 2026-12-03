package com.surfacedual.launcher;

import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.TextView;

/**
 * "Continuar aquí": pastilla de 20 s con "Continuar: dominio" cuando Windows tenía una página abierta al quitar el teclado.
 * Un toque la abre con el navegador de Android; sola se va a los 20 s (un solo temporizador, sin sondeo). Solo http(s).
 * Lo manda OrdenPanel (extra "continuar", permiso DUMP: solo el agente); el agente ya validó el URL, aquí se vuelve a comprobar.
 */
final class Continuar {
    private static TextView vista;
    private static final Handler h = new Handler(Looper.getMainLooper());
    private static Runnable quitar;

    static void mostrar(Context c, String url) {
        Uri u = Uri.parse(url);
        String host = u.getHost();
        if (host == null || url.length() > 2000 || u.getUserInfo() != null || !("http".equals(u.getScheme()) || "https".equals(u.getScheme())) || !Settings.canDrawOverlays(c)) return;
        retirar(c);
        WindowManager wm = c.getSystemService(WindowManager.class);
        float d = c.getResources().getDisplayMetrics().density;
        TextView v = new TextView(c);
        v.setText(Idioma.t("Continuar: ", "Continue: ") + (host.startsWith("www.") ? host.substring(4) : host));
        v.setTextColor(Color.WHITE); v.setTextSize(15); v.setTypeface(Typeface.DEFAULT_BOLD);
        v.setSingleLine(true); v.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        v.setPadding((int) (20 * d), (int) (12 * d), (int) (20 * d), (int) (12 * d));
        GradientDrawable fondo = new GradientDrawable();
        fondo.setColor(0xF2202020); fondo.setCornerRadius(100 * d); fondo.setStroke((int) d, Tema.acento);
        v.setBackground(fondo);
        v.setOnClickListener(x -> {
            retirar(c);
            try { c.startActivity(new Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); } catch (RuntimeException e) { }   // sin navegador o bloqueado: nada
        });
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL; p.y = (int) (96 * d);   // bajo la barra de estado, que se queda los toques de arriba
        p.setTitle("SurfaceDual continuar");
        try { wm.addView(v, p); } catch (RuntimeException e) { return; }
        vista = v;
        quitar = () -> retirar(c);
        h.postDelayed(quitar, 20000);
    }

    private static void retirar(Context c) {
        if (quitar != null) h.removeCallbacks(quitar);
        quitar = null;
        if (vista == null) return;
        try { c.getSystemService(WindowManager.class).removeView(vista); } catch (RuntimeException e) { }
        vista = null;
    }
}
