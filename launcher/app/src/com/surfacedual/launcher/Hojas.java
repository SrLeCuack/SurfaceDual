package com.surfacedual.launcher;

import android.app.Activity;
import android.app.UiModeManager;
import android.app.WallpaperColors;
import android.app.WallpaperManager;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextClock;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Ajustes del inicio (fotos F y G) y "Fondo de pantalla y estilo" (foto H), como hojas dentro del inicio: abren al instante. */
final class Hojas {
    static final int PEDIR_IMAGEN = 52;
    static int destino = WallpaperManager.FLAG_SYSTEM | WallpaperManager.FLAG_LOCK;   // dónde se pone el fondo elegido

    // ---------- ajustes del inicio ----------

    static void ajustes(Inicio ini) {
        LinearLayout c = columna(ini);
        boolean vertical = ini.getResources().getConfiguration().orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT;

        LinearLayout g1 = grupo(ini, c);
        TextView tam = titulo(ini, Idioma.t("Tamaño de los iconos en el inicio y el cajón", "Icon size on the Home screen and app drawer"));
        tam.setPadding(ini.dp(20), ini.dp(16), ini.dp(20), 0);
        g1.addView(tam);
        g1.addView(new Paneles.Deslizador(ini, ini.ico("ic_apps"), (ini.icono() - 48) / 32f, v -> {
            ini.prefs.edit().putInt("icono", 48 + Math.round(v * 32)).apply();
            ini.rehacerAlCerrar = true;
        }), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ini.dp(56)));
        g1.addView(interruptorFila(ini, Idioma.t("Mostrar los nombres de las apps en el inicio", "Show app names on the Home screen"), null, "etiquetas", true, () -> ini.notificarRejillas()));

        LinearLayout g2 = grupo(ini, c);
        g2.addView(cicloFila(ini, Idioma.t("Cuadrícula de la pantalla de inicio", "Home screen grid"), "columnas", vertical ? 4 : 6, 3, 10));
        g2.addView(cicloFila(ini, Idioma.t("Cuadrícula del cajón de apps", "App drawer grid"), "columnas_cajon", vertical ? 5 : 8, 4, 12));

        LinearLayout g3 = grupo(ini, c);
        g3.addView(interruptorFila(ini, Idioma.t("Añadir página de medios al inicio", "Add media page to Home screen"), "Google Discover", "discover", true, () -> ini.rehacerAlCerrar = true));
        g3.addView(interruptorFila(ini, Idioma.t("Usar el Discover de Google", "Use Google Discover"), Idioma.t("Necesita tu cuenta de Google en Android; si no, noticias de Google Noticias", "Needs your Google account on Android; otherwise, headlines from Google News"),
                "discover_google", true, () -> {
            ini.rehacerAlCerrar = true;
            if (ini.discover.usarGoogle()) ini.discover.alIniciar(); else ini.discover.cerrar();
        }));
        g3.addView(interruptorFila(ini, Idioma.t("Mostrar apps recientes en el dock", "Show recent apps in the dock"), Idioma.t("Hasta 3 apps", "Up to 3 apps"), "dock_recientes", false, () -> ini.rehacerAlCerrar = true));
        g3.addView(interruptorFila(ini, Idioma.t("Bloquear el diseño del inicio", "Lock Home screen layout"), Idioma.t("Evita que se quiten o muevan iconos, widgets y páginas.", "Prevents icons, widgets and pages from being removed or moved."), "bloqueo", false, null));
        g3.addView(interruptorFila(ini, Idioma.t("Puntos de notificación en los iconos", "Notification dots on app icons"), null, "puntos", true, () -> ini.notificarRejillas()));
        g3.addView(interruptorFila(ini, Idioma.t("Deslizar hacia abajo para las notificaciones", "Swipe down for notifications"), Idioma.t("En cualquier parte vacía del inicio", "Anywhere empty on the Home screen"), "deslizar_noti", true, null));
        g3.addView(interruptorFila(ini, Idioma.t("Tocar dos veces para apagar la pantalla", "Double tap to turn off screen"), null, "doble_toque", true, null));
        g3.addView(interruptorFila(ini, Idioma.t("Paneles Edge", "Edge panels"), Idioma.t("Asa en el borde derecho con tus apps favoritas (mantenla para moverla)", "Handle on the right edge with your favorite apps (hold it to move it)"), "edge", true,
                () -> Borde.de(ini).actualizar()));

        LinearLayout g4 = grupo(ini, c);
        UiModeManager um = ini.getSystemService(UiModeManager.class);
        boolean oscuro = um != null && um.getNightMode() != UiModeManager.MODE_NIGHT_NO;
        View[] interruptor = new View[1];
        LinearLayout tema = fila(ini, Idioma.t("Tema oscuro", "Dark theme"), Idioma.t("Android y sus apps (Ajustes incluido)", "Android and its apps, including Settings"), null);
        interruptor[0] = interruptor(ini, oscuro);
        tema.addView(interruptor[0], new LinearLayout.LayoutParams(ini.dp(44), ini.dp(26)));
        boolean[] estado = {oscuro};
        tema.setOnClickListener(v -> {
            boolean nuevo = !estado[0];
            Inicio.peticionAgente(ini, "tema " + (nuevo ? "oscuro" : "claro"), r -> {
                estado[0] = nuevo;
                tema.setStateDescription(nuevo ? Idioma.t("Activado", "On") : Idioma.t("Desactivado", "Off"));
                ponerInterruptor(ini, interruptor[0], nuevo);
            }, () -> Toast.makeText(ini, Idioma.t("Cambiar el tema necesita el agente del sistema", "Changing the theme needs the system agent"), Toast.LENGTH_SHORT).show());
        });
        tema.setFocusable(true);   // accesibilidad: interruptor para TalkBack (rol y estado)
        tema.setStateDescription(oscuro ? Idioma.t("Activado", "On") : Idioma.t("Desactivado", "Off"));
        tema.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View h, android.view.accessibility.AccessibilityNodeInfo n) {
                super.onInitializeAccessibilityNodeInfo(h, n);
                n.setClassName("android.widget.Switch"); n.setCheckable(true); n.setChecked(estado[0]);
            }
        });
        g4.addView(tema);
        g4.addView(fila(ini, Idioma.t("Fondo de pantalla y estilo", "Wallpaper & style"), null, v -> fondo(ini)));

        TextView ver = new TextView(ini);
        ini.estilo(ver, 13, false, Inicio.TEXTO3);
        ver.setText(Idioma.t("Surface Dual Launcher · gestos: deslizar de lado = páginas · hacia arriba = cajón · pellizcar = editar",
                "Surface Dual Launcher · gestures: swipe sideways = pages · swipe up = app drawer · pinch = edit"));
        ver.setPadding(ini.dp(20), ini.dp(16), ini.dp(20), 0);
        c.addView(ver);
        ini.abrirHoja(Idioma.t("Ajustes de la pantalla de inicio", "Home screen settings"), c, true);
    }

    static LinearLayout columna(Inicio ini) {
        LinearLayout c = new LinearLayout(ini);
        c.setOrientation(LinearLayout.VERTICAL);
        return c;
    }

    static LinearLayout grupo(Inicio ini, LinearLayout c) {
        LinearLayout g = new LinearLayout(ini);
        g.setOrientation(LinearLayout.VERTICAL);
        g.setBackground(ini.fondo(0x14FFFFFF, 0x14FFFFFF, Fluent.CONTENEDOR));
        g.setPadding(0, ini.dp(4), 0, ini.dp(4));
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        l.topMargin = ini.dp(16);
        c.addView(g, l);
        return g;
    }

    static TextView titulo(Inicio ini, String s) {
        TextView t = new TextView(ini);
        ini.estilo(t, 16, false, Color.WHITE);
        t.setText(s);
        return t;
    }

    static LinearLayout fila(Inicio ini, String titulo, String sub, View.OnClickListener al) {
        LinearLayout f = new LinearLayout(ini);
        f.setGravity(Gravity.CENTER_VERTICAL);
        f.setPadding(ini.dp(20), ini.dp(12), ini.dp(20), ini.dp(12));
        f.setMinimumHeight(ini.dp(60));
        f.setBackground(ini.seleccionable());
        LinearLayout textos = new LinearLayout(ini);
        textos.setOrientation(LinearLayout.VERTICAL);
        textos.addView(titulo(ini, titulo));
        if (sub != null) {
            TextView s = new TextView(ini);
            ini.estilo(s, 13, false, Tema.acento);
            s.setText(sub);
            s.setTag("sub");
            textos.addView(s);
        }
        f.addView(textos, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (al != null) f.setOnClickListener(al);
        return f;
    }

    static View interruptorFila(Inicio ini, String titulo, String sub, String pref, boolean omision, Runnable despues) {
        LinearLayout f = fila(ini, titulo, sub, null);
        boolean on = ini.prefs.getBoolean(pref, omision);
        View i = interruptor(ini, on);
        f.addView(i, new LinearLayout.LayoutParams(ini.dp(44), ini.dp(26)));
        // Accesibilidad: la fila entera es un interruptor para TalkBack (nombre, rol y estado) y se puede activar con teclado
        f.setFocusable(true);
        f.setStateDescription(on ? Idioma.t("Activado", "On") : Idioma.t("Desactivado", "Off"));
        f.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View h, android.view.accessibility.AccessibilityNodeInfo n) {
                super.onInitializeAccessibilityNodeInfo(h, n);
                n.setClassName("android.widget.Switch"); n.setCheckable(true); n.setChecked(ini.prefs.getBoolean(pref, omision));
            }
        });
        f.setOnClickListener(v -> {
            boolean nuevo = !ini.prefs.getBoolean(pref, omision);
            ini.prefs.edit().putBoolean(pref, nuevo).apply();
            f.setStateDescription(nuevo ? Idioma.t("Activado", "On") : Idioma.t("Desactivado", "Off"));
            ponerInterruptor(ini, i, nuevo);
            if (despues != null) despues.run();
        });
        return f;
    }

    /** Fila que recorre valores (columnas de la cuadrícula) a cada toque. */
    static View cicloFila(Inicio ini, String titulo, String pref, int omision, int min, int max) {
        LinearLayout f = fila(ini, titulo, ini.prefs.getInt(pref, omision) + Idioma.t(" columnas", " columns"), null);
        f.setOnClickListener(v -> {
            int n = ini.prefs.getInt(pref, omision) + 1;
            if (n > max) n = min;
            ini.prefs.edit().putInt(pref, n).apply();
            ((TextView) f.findViewWithTag("sub")).setText(n + Idioma.t(" columnas", " columns"));
            ini.rehacerAlCerrar = true;
        });
        return f;
    }

    /** Interruptor de Windows 11: pista redonda (acento si está activado) y pulgar. */
    static View interruptor(Inicio ini, boolean on) {
        FrameLayout pista = new FrameLayout(ini);
        View pulgar = new View(ini);
        pista.addView(pulgar, new FrameLayout.LayoutParams(ini.dp(14), ini.dp(14), Gravity.CENTER_VERTICAL | Gravity.START));
        ponerInterruptor(ini, pista, on);
        return pista;
    }

    static void ponerInterruptor(Inicio ini, View v, boolean on) {
        FrameLayout pista = (FrameLayout) v;
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(ini.dp(13));
        g.setColor(on ? Tema.acento : 0x14FFFFFF);
        g.setStroke(ini.dp(1), on ? Tema.acento : 0x99FFFFFF);
        pista.setBackground(g);
        View pulgar = pista.getChildAt(0);
        GradientDrawable p = new GradientDrawable();
        p.setShape(GradientDrawable.OVAL);
        p.setColor(on ? 0xFF003049 : 0xCCFFFFFF);
        pulgar.setBackground(p);
        FrameLayout.LayoutParams l = (FrameLayout.LayoutParams) pulgar.getLayoutParams();
        l.gravity = Gravity.CENTER_VERTICAL | (on ? Gravity.END : Gravity.START);
        l.leftMargin = l.rightMargin = ini.dp(6);
        pulgar.setLayoutParams(l);
    }

    // ---------- fondo de pantalla y estilo (foto H) ----------

    static void fondo(Inicio ini) {
        LinearLayout c = columna(ini);
        LinearLayout previas = new LinearLayout(ini);
        int ancho = Math.min(ini.dp(760), ini.getResources().getDisplayMetrics().widthPixels - ini.dp(64));
        int w = (ancho - ini.dp(20)) / 2, h = w * Vidrio.pantalla(ini)[1] / Vidrio.pantalla(ini)[0];
        previas.addView(previa(ini, true), new LinearLayout.LayoutParams(w, h));
        LinearLayout.LayoutParams l2 = new LinearLayout.LayoutParams(w, h);
        l2.leftMargin = ini.dp(20);
        previas.addView(previa(ini, false), l2);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h);
        lp.topMargin = ini.dp(12);
        c.addView(previas, lp);

        LinearLayout g1 = grupo(ini, c);
        g1.addView(fila(ini, Idioma.t("Cambiar fondos de pantalla", "Change wallpapers"), null, v -> galeria(ini)));
        LinearLayout g2 = grupo(ini, c);
        LinearLayout paleta = fila(ini, Idioma.t("Paleta de colores", "Color palette"), Idioma.t("Colores tomados de tu fondo de pantalla", "Colors from your wallpaper"), v -> {
            try { ini.startActivity(new Intent(Intent.ACTION_SET_WALLPAPER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
            catch (ActivityNotFoundException e) { Toast.makeText(ini, Idioma.t("No hay app de estilo en el sistema", "No style app on this system"), Toast.LENGTH_SHORT).show(); }
        });
        paleta.addView(muestras(ini));
        g2.addView(paleta);
        LinearLayout g3 = grupo(ini, c);
        g3.addView(interruptorFila(ini, Idioma.t("Atenuar el fondo de pantalla con el modo oscuro", "Dim wallpaper with dark theme"), null, "atenuar", true, ini::atenuar));
        g3.addView(interruptorFila(ini, Idioma.t("Usar el fondo de Windows", "Use the Windows wallpaper"), Idioma.t("Inicio y bloqueo cambian cuando cambia el de Windows", "Home and lock screen follow Windows"),
            "fondo_windows", true, () -> {
                if (!ini.prefs.getBoolean("fondo_windows", true)) return;
                ini.prefs.edit().remove("fondo_sha").remove("fondo_ids").apply();   // vuelve a seguirlo: se pide de nuevo, aunque fuera el mismo
                new Thread(() -> pedirFondo(ini.getApplicationContext())).start();
            }));
        ini.abrirHoja(Idioma.t("Fondo de pantalla y estilo", "Wallpaper & style"), c, true);
    }

    /** Vista previa del bloqueo (con la hora) o del inicio (con el dock), sobre la copia reducida del fondo. */
    static View previa(Inicio ini, boolean bloqueo) {
        FrameLayout f = new FrameLayout(ini);
        f.setBackground(ini.fondo(0xFF101014, 0x26FFFFFF, Fluent.CONTENEDOR));
        f.setClipToOutline(true);
        ImageView img = new ImageView(ini);
        img.setScaleType(ImageView.ScaleType.CENTER_CROP);
        img.setImageBitmap(Vidrio.nitido != null ? Vidrio.nitido : Vidrio.chico);
        f.addView(img, Inicio.lleno());
        if (bloqueo) {
            TextClock hora = new TextClock(ini);
            hora.setFormat12Hour("h:mm");
            hora.setFormat24Hour("H:mm");
            ini.estilo(hora, 30, true, Color.WHITE);
            hora.setShadowLayer(ini.dp(6), 0, 0, 0x99000000);
            FrameLayout.LayoutParams l = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
            l.topMargin = ini.dp(18);
            f.addView(hora, l);
        } else {
            LinearLayout dock = new LinearLayout(ini);
            dock.setGravity(Gravity.CENTER);
            dock.setPadding(ini.dp(8), ini.dp(4), ini.dp(8), ini.dp(4));
            dock.setBackground(ini.fondo(0x661A1A1E, 0, Fluent.CONTROL));
            for (String pkg : ini.dock()) {
                Inicio.App a = ini.buscar(pkg);
                if (a == null) continue;
                ImageView i = new ImageView(ini);
                i.setImageDrawable(a.icono);
                LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(ini.dp(18), ini.dp(18));
                l.leftMargin = l.rightMargin = ini.dp(3);
                dock.addView(i, l);
            }
            FrameLayout.LayoutParams l = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            l.bottomMargin = ini.dp(12);
            f.addView(dock, l);
        }
        f.setForeground(ini.seleccionable());
        f.setOnClickListener(v -> { destino = bloqueo ? WallpaperManager.FLAG_LOCK : WallpaperManager.FLAG_SYSTEM; galeria(ini); });
        return f;
    }

    static View muestras(Inicio ini) {
        LinearLayout m = new LinearLayout(ini);
        m.setOrientation(LinearLayout.VERTICAL);
        int[] colores = {0xFF60CDFF, 0xFF4A35A8, 0xFF1E9BC8};
        try {
            WallpaperColors w = WallpaperManager.getInstance(ini).getWallpaperColors(WallpaperManager.FLAG_SYSTEM);
            if (w != null) {
                colores[0] = w.getPrimaryColor().toArgb();
                if (w.getSecondaryColor() != null) colores[1] = w.getSecondaryColor().toArgb();
                if (w.getTertiaryColor() != null) colores[2] = w.getTertiaryColor().toArgb();
            }
        } catch (RuntimeException ignored) { }
        for (int k = 0; k < 3; k++) {
            View v = new View(ini);
            GradientDrawable g = new GradientDrawable();
            g.setColor(colores[k]);
            g.setCornerRadii(k == 0 ? new float[]{8, 8, 8, 8, 0, 0, 0, 0} : k == 2 ? new float[]{0, 0, 0, 0, 8, 8, 8, 8} : new float[8]);
            v.setBackground(g);
            m.addView(v, new LinearLayout.LayoutParams(ini.dp(26), ini.dp(12)));
        }
        return m;
    }

    /** Elegir fondo: imágenes de Imágenes/Descargas/DCIM (si el agente dio acceso), el selector de fotos o el del sistema. */
    static void galeria(Inicio ini) {
        LinearLayout c = columna(ini);
        LinearLayout destinos = new LinearLayout(ini);
        String[] nombres = {Idioma.t("Inicio y bloqueo", "Home and lock screens"), Idioma.t("Inicio", "Home screen"), Idioma.t("Pantalla de bloqueo", "Lock screen")};
        int[] valores = {WallpaperManager.FLAG_SYSTEM | WallpaperManager.FLAG_LOCK, WallpaperManager.FLAG_SYSTEM, WallpaperManager.FLAG_LOCK};
        List<TextView> pastillas = new ArrayList<>();
        for (int k = 0; k < 3; k++) {
            int val = valores[k];
            TextView p = new TextView(ini);
            ini.estilo(p, 14, true, Color.WHITE);
            p.setText(nombres[k]);
            p.setGravity(Gravity.CENTER);
            p.setPadding(ini.dp(18), ini.dp(10), ini.dp(18), ini.dp(10));
            p.setOnClickListener(v -> { destino = val; for (TextView x : pastillas) marcarPastilla(ini, x, x == v); });
            pastillas.add(p);
            marcarPastilla(ini, p, destino == val);
            LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            l.rightMargin = ini.dp(10);
            destinos.addView(p, l);
        }
        c.addView(destinos);
        LinearLayout g = grupo(ini, c);
        g.addView(fila(ini, Idioma.t("Elegir de Fotos", "Choose from Photos"), Idioma.t("Selector de fotos del sistema (sin permisos)", "System photo picker (no permissions)"), v -> {
            try { ini.startActivityForResult(new Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*"), PEDIR_IMAGEN); }
            catch (ActivityNotFoundException e) {
                try { ini.startActivityForResult(new Intent(Intent.ACTION_GET_CONTENT).setType("image/*"), PEDIR_IMAGEN); }
                catch (ActivityNotFoundException e2) { Toast.makeText(ini, Idioma.t("No hay selector de imágenes", "No image picker available"), Toast.LENGTH_SHORT).show(); }
            }
        }));
        g.addView(fila(ini, Idioma.t("Fondos del sistema", "System wallpapers"), Idioma.t("Fondo y estilo de Android", "Android wallpaper & style"), v -> {
            try { ini.startActivity(Intent.createChooser(new Intent(Intent.ACTION_SET_WALLPAPER), Idioma.t("Fondo de pantalla", "Wallpaper")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
            catch (ActivityNotFoundException e) { Toast.makeText(ini, Idioma.t("No hay selector de fondos en el sistema", "No wallpaper picker on this system"), Toast.LENGTH_SHORT).show(); }
        }));
        // shortcut: se listan en el hilo principal (pocas carpetas, sin subcarpetas); pasarlo a un hilo si hay miles de fotos.
        List<File> imagenes = new ArrayList<>();
        for (String d : new String[]{Environment.DIRECTORY_PICTURES, Environment.DIRECTORY_DOWNLOADS, Environment.DIRECTORY_DCIM}) {
            File[] l = Environment.getExternalStoragePublicDirectory(d).listFiles();
            if (l != null) for (File f : l) if (f.isFile() && f.getName().toLowerCase().matches(".*\\.(jpe?g|png|webp)$")) imagenes.add(f);
        }
        imagenes.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        if (!imagenes.isEmpty()) {
            TextView t = titulo(ini, Idioma.t("Tus imágenes", "Your images"));
            t.setPadding(ini.dp(4), ini.dp(24), 0, ini.dp(8));
            c.addView(t);
            GridLayout rejilla = new GridLayout(ini);
            rejilla.setColumnCount(4);
            int ancho = Math.min(ini.dp(760), ini.getResources().getDisplayMetrics().widthPixels - ini.dp(64));
            int lado = (ancho - ini.dp(12) * 3) / 4, alto = lado * 2 / 3;
            for (File f : imagenes.subList(0, Math.min(40, imagenes.size()))) {
                ImageView i = new ImageView(ini);
                i.setScaleType(ImageView.ScaleType.CENTER_CROP);
                i.setBackground(ini.fondo(0xFF1A1A1E, 0, Fluent.CONTROL));
                i.setClipToOutline(true);
                i.setForeground(ini.seleccionable());
                GridLayout.LayoutParams l = new GridLayout.LayoutParams();
                l.width = lado; l.height = alto;
                l.setMargins(0, 0, ini.dp(12), ini.dp(12));
                rejilla.addView(i, l);
                i.setOnClickListener(v -> aplicar(ini, () -> new FileInputStream(f)));
                Vidrio.hilo.execute(() -> {
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inJustDecodeBounds = true;
                    BitmapFactory.decodeFile(f.getPath(), o);
                    o.inSampleSize = Math.max(1, Math.min(o.outWidth / lado, o.outHeight / alto));
                    o.inJustDecodeBounds = false;
                    Bitmap b = BitmapFactory.decodeFile(f.getPath(), o);
                    if (b != null) Vidrio.principal.post(() -> i.setImageBitmap(b));
                });
            }
            c.addView(rejilla);
        }
        ini.abrirHoja(Idioma.t("Cambiar fondos de pantalla", "Change wallpapers"), c, true);
    }

    static void marcarPastilla(Inicio ini, TextView p, boolean on) {
        p.setBackground(ini.fondo(on ? Tema.acento : 0x14FFFFFF, on ? Tema.acento : 0x33FFFFFF, Fluent.CONTROL));
        p.setTextColor(on ? 0xFF003049 : Color.WHITE);
    }

    interface Fuente { InputStream abrir() throws Exception; }

    /** Pone el fondo y rehace el vidrio con la misma imagen, sin leer el fondo del sistema. Hilo de trabajo. */
    static void poner(Context c, Fuente f, int donde) throws Exception {
        try (InputStream in = f.abrir()) { WallpaperManager.getInstance(c).setStream(in, null, true, donde); }
        if ((donde & WallpaperManager.FLAG_SYSTEM) != 0) vidrio(c, f);
    }
    static void vidrio(Context c, Fuente f) throws Exception {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inSampleSize = 4;
        Bitmap b;
        try (InputStream in = f.abrir()) { b = BitmapFactory.decodeStream(in, null, o); }
        if (b != null) Vidrio.calcular(c, b);
    }

    // ---------- fondo de Windows (F7/plan/escritorio_112_tandaFG.md) ----------
    // Al conectar, el launcher pide "fondo <sha16 que tiene|->" y el Visor manda el de Windows en trozos "fondo <sha16> <i>/<n> <base64>" (solo de la
    // puerta de enlace: AWindows.deWindows). Completo y comprobado (SHA, JPEG, medidas) va a inicio y bloqueo. Si el usuario pone otro fondo en Android
    // (cambian los getWallpaperId desde la última vez), se deja de seguir el de Windows. Ni la imagen ni nada de ella va a registros.
    static final Llegada llegada = new Llegada();
    static File fondoPendiente; static boolean fondoEnCola;   // un solo fondo esperando a ponerse y una sola tarea en Vidrio.hilo (con Hojas.class)
    static final Object IDS = new Object();   // comprobar ids y poner+guardar ids, sin mezclarse: si no, el fondo que pone el launcher pasaría por elegido

    /** ¿Se sigue el fondo de Windows? Si el usuario cambió el fondo desde la última vez que se puso, ya no (y se apaga). */
    static boolean siguiendo(Context c, SharedPreferences p) {
        synchronized (IDS) { return siguiendoSinCerrojo(c, p); }
    }
    private static boolean siguiendoSinCerrojo(Context c, SharedPreferences p) {
        if (!p.contains("fondo_windows")) {   // primera vez (p. ej. desde la 1.1.1): no pisar un fondo ya elegido
            Boolean propio = fondoPropio(c);
            if (propio == null) return false;   // sin poder mirarlo: ni se sigue ni se decide; se vuelve a mirar en la próxima conexión
            p.edit().putBoolean("fondo_windows", !propio).apply();
        }
        if (!p.getBoolean("fondo_windows", true)) return false;
        if (!p.contains("fondo_ids") || p.getString("fondo_ids", "").equals(ids(c))) return true;
        p.edit().putBoolean("fondo_windows", false).apply();
        return false;
    }
    /** ¿Hay un fondo elegido (animado, o archivo propio en inicio o bloqueo)? El de fábrica no tiene archivo. null: no se pudo mirar.
     *  shortcut: un fondo de Windows ya puesto y los datos del launcher borrados cuentan como elegido (se vuelve a encender a mano). */
    static Boolean fondoPropio(Context c) {
        WallpaperManager wm = WallpaperManager.getInstance(c);
        try {
            for (int f : new int[] {WallpaperManager.FLAG_SYSTEM, WallpaperManager.FLAG_LOCK}) {
                if (wm.getWallpaperInfo(f) != null) return true;   // animado (API 34)
                try (android.os.ParcelFileDescriptor d = wm.getWallpaperFile(f)) { if (d != null) return true; }
            }
            return false;
        } catch (Exception e) { return null; }
    }
    static String ids(Context c) {
        WallpaperManager wm = WallpaperManager.getInstance(c);
        return wm.getWallpaperId(WallpaperManager.FLAG_SYSTEM) + "," + wm.getWallpaperId(WallpaperManager.FLAG_LOCK);
    }

    /** Al conectar el Visor o al volver a encender la fila: pide el fondo diciendo cuál se tiene. Nunca en el hilo principal. */
    static void pedirFondo(Context c) {
        SharedPreferences p = c.getSharedPreferences("inicio", Context.MODE_PRIVATE);
        if (siguiendo(c, p)) AWindows.alVisor("fondo " + p.getString("fondo_sha", "-"));
    }

    /** Un trozo del Visor (hilo de AWindows; dos conexiones a la vez solo un instante, de ahí synchronized). */
    static synchronized void fondoDelVisor(Context c, String l) {
        SharedPreferences p = c.getSharedPreferences("inicio", Context.MODE_PRIVATE);
        File tmp = new File(c.getFilesDir(), "fondo.tmp");
        if (!p.getBoolean("fondo_windows", true)) {   // ya no se sigue: lo a medias fuera y, al empezar un envío, que el Visor deje de mandar
            llegada.cerrar(); tmp.delete();
            if (l.matches("fondo [0-9a-f]{16} 0/.*")) AWindows.alVisor("fondo no");
            return;
        }
        int r = llegada.trozo(tmp, l);
        if (r < 0) tmp.delete();
        if (r != 1) return;
        String sha = llegada.sha;
        File listo = new File(c.getFilesDir(), "fondo-" + sha + ".jpg");   // uno por envío: el siguiente no pisa el que se está poniendo
        if (sha.equals(p.getString("fondo_sha", "")) || !tmp.renameTo(listo)) { tmp.delete(); return; }   // el mismo de antes
        if (fondoPendiente != null && !fondoPendiente.equals(listo)) fondoPendiente.delete();   // aún sin poner: solo cuenta el último
        fondoPendiente = listo;
        if (fondoEnCola) return;
        fondoEnCola = true;
        Context app = c.getApplicationContext();
        Vidrio.hilo.execute(() -> ponerPendiente(app, p));
    }

    /** Pone el último fondo de Windows completo (Vidrio.hilo): comprueba que se sigue y las medidas, y borra su archivo. */
    static void ponerPendiente(Context app, SharedPreferences p) {
        File f;
        synchronized (Hojas.class) { f = fondoPendiente; fondoPendiente = null; fondoEnCola = false; }
        if (f == null) return;
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getPath(), o);
            if (!"image/jpeg".equals(o.outMimeType) || o.outWidth < 1 || o.outHeight < 1 || o.outWidth > 8192 || o.outHeight > 8192 || (long) o.outWidth * o.outHeight > 40_000_000L) return;
            synchronized (IDS) {
                if (!siguiendoSinCerrojo(app, p)) return;
                try (InputStream in = new FileInputStream(f)) { WallpaperManager.getInstance(app).setStream(in, null, true, WallpaperManager.FLAG_SYSTEM | WallpaperManager.FLAG_LOCK); }
                p.edit().putString("fondo_sha", f.getName().substring(6, 22)).putString("fondo_ids", ids(app)).apply();   // "fondo-<sha16>.jpg"
            }
            vidrio(app, () -> new FileInputStream(f));
        } catch (Exception e) {
        } finally { f.delete(); }
    }

    /** Une los trozos en orden en un archivo; con un hueco, otro sha, más de 4 MB, base64 malo o SHA que no cuadra, lo descarta todo. Sin Android: autoprueba en launcher/pruebas/PruebaLlegada.java. */
    static final class Llegada {
        static final java.util.regex.Pattern TROZO = java.util.regex.Pattern.compile("fondo ([0-9a-f]{16}) (\\d{1,3})/(\\d{1,3}) ([A-Za-z0-9+/]{2,32768}={0,2})");   // el último trozo puede ser "xx==" (el decodificador valida el relleno)
        static final long TOPE = 4 << 20;
        String sha; int sig, n; long bytes; FileOutputStream out; MessageDigest md;

        /** 1 = completo y con su SHA (en f, cerrado); 0 = sigue; -1 = no vale y se descartó lo que había. */
        int trozo(File f, String l) {
            try {
                java.util.regex.Matcher m = TROZO.matcher(l);
                if (!m.matches()) throw new IOException();
                int i = Integer.parseInt(m.group(2)), total = Integer.parseInt(m.group(3));
                if (i == 0) {
                    cerrar();
                    if (total < 1 || total > 200) throw new IOException();
                    sha = m.group(1); n = total; sig = 0; bytes = 0; md = MessageDigest.getInstance("SHA-256"); out = new FileOutputStream(f);
                }
                if (out == null || !m.group(1).equals(sha) || i != sig || total != n) throw new IOException();
                byte[] b = java.util.Base64.getDecoder().decode(m.group(4));
                if ((bytes += b.length) > TOPE) throw new IOException();
                out.write(b); md.update(b);
                if (++sig < n) return 0;
                cerrar();
                byte[] d = md.digest(); StringBuilder h = new StringBuilder();
                for (int k = 0; k < 8; k++) h.append(String.format("%02x", d[k]));
                if (h.toString().equals(sha)) return 1;
            } catch (Exception e) { cerrar(); }
            sha = null;
            return -1;
        }
        void cerrar() { if (out != null) try { out.close(); } catch (IOException e) { } out = null; }
    }

    static void imagenElegida(Inicio ini, int res, Intent datos) {
        Uri u = datos == null ? null : datos.getData();
        if (res == Activity.RESULT_OK && u != null) aplicar(ini, () -> ini.getContentResolver().openInputStream(u));
    }

    /** Pone la imagen como fondo (en otro hilo) y rehace el vidrio con ella misma, sin leer el fondo del sistema. */
    static void aplicar(Inicio ini, Fuente f) {
        Toast.makeText(ini, Idioma.t("Poniendo el fondo…", "Setting wallpaper…"), Toast.LENGTH_SHORT).show();
        int donde = destino;
        Vidrio.hilo.execute(() -> {
            try {
                poner(ini.getApplicationContext(), f, donde);
                ini.prefs.edit().putBoolean("fondo_windows", false).apply();   // el usuario eligió uno: deja de seguir el de Windows
                Vidrio.principal.post(() -> { ini.cerrarHoja(); Toast.makeText(ini, Idioma.t("Fondo de pantalla cambiado", "Wallpaper changed"), Toast.LENGTH_SHORT).show(); });
            } catch (Exception e) {
                Vidrio.principal.post(() -> Toast.makeText(ini, Idioma.t("No se pudo poner ese fondo", "Couldn't set that wallpaper"), Toast.LENGTH_SHORT).show());
            }
        });
    }

}
