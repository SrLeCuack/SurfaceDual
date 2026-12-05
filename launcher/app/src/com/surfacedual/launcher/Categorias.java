package com.surfacedual.launcher;

import android.content.pm.ApplicationInfo;
import java.util.Set;

/**
 * Grupo de cada app para "Todo" por categorías de la ventana de apps (como la vista Categoría de Inicio de Windows 11).
 * Puro (las constantes de ApplicationInfo se copian al compilar). Autotest:
 * java -ea -cp launcher/build_tandaA/clases com.surfacedual.launcher.Categorias
 */
final class Categorias {
    static final int GOOGLE = 0, STREAMING = 1, JUEGOS = 2, UTILIDADES = 3, PRODUCTIVIDAD = 4, REDES = 5, OTROS = 6;
    /** {español, inglés}, en el orden en que salen las tarjetas: el del pedido del dueño, "Otros" al final. */
    static final String[][] GRUPOS = { { "Google", "Google" }, { "Streaming", "Streaming" }, { "Juegos", "Games" },
            { "Utilidades y herramientas", "Utilities & tools" }, { "Productividad", "Productivity" }, { "Redes sociales", "Social" }, { "Otros", "Other" } };
    // Lo que Android no clasifica (suelen venir sin categoría): van antes que la regla de Google para que YouTube sea Streaming.
    static final Set<String> DE_STREAMING = Set.of("com.netflix.mediaclient", "com.disney.disneyplus", "com.amazon.avod.thirdpartyclient",
            "com.crunchyroll.crunchyroid", "com.spotify.music", "com.google.android.youtube", "com.google.android.apps.youtube.music");

    /** categoria = ApplicationInfo.category; sistema = FLAG_SYSTEM (Ajustes, Archivos, Cámara...: utilidades, como en Windows). */
    static int de(String pkg, int categoria, boolean sistema) {
        if (DE_STREAMING.contains(pkg)) return STREAMING;
        if (pkg.startsWith("com.google.") || pkg.equals("com.android.chrome") || pkg.equals("com.android.vending")) return GOOGLE;
        switch (categoria) {
            case ApplicationInfo.CATEGORY_GAME: return JUEGOS;
            case ApplicationInfo.CATEGORY_AUDIO: case ApplicationInfo.CATEGORY_VIDEO: return STREAMING;
            case ApplicationInfo.CATEGORY_SOCIAL: return REDES;
            case ApplicationInfo.CATEGORY_PRODUCTIVITY: return PRODUCTIVIDAD;
            case ApplicationInfo.CATEGORY_IMAGE: case ApplicationInfo.CATEGORY_MAPS: case ApplicationInfo.CATEGORY_NEWS:
            case ApplicationInfo.CATEGORY_ACCESSIBILITY: return UTILIDADES;
            default: return sistema ? UTILIDADES : OTROS;
        }
    }

    public static void main(String[] x) {
        check(de("com.google.android.youtube", ApplicationInfo.CATEGORY_VIDEO, true) == STREAMING, "YouTube: streaming antes que Google");
        check(de("com.google.android.gm", ApplicationInfo.CATEGORY_PRODUCTIVITY, true) == GOOGLE, "Gmail: Google antes que la categoría");
        check(de("com.android.chrome", -1, true) == GOOGLE && de("com.android.vending", -1, true) == GOOGLE, "Chrome y Play");
        check(de("com.netflix.mediaclient", -1, false) == STREAMING, "Netflix sin categoría");
        check(de("a.juego", ApplicationInfo.CATEGORY_GAME, false) == JUEGOS && de("a.musica", ApplicationInfo.CATEGORY_AUDIO, false) == STREAMING, "juego y audio");
        check(de("a.red", ApplicationInfo.CATEGORY_SOCIAL, false) == REDES && de("a.doc", ApplicationInfo.CATEGORY_PRODUCTIVITY, false) == PRODUCTIVIDAD, "red y productividad");
        check(de("a.mapa", ApplicationInfo.CATEGORY_MAPS, false) == UTILIDADES && de("com.android.settings", -1, true) == UTILIDADES, "mapas y sistema");
        check(de("com.surfacedual.pruebadrm", -1, false) == OTROS && de("a.b", 99, false) == OTROS, "sin categoría: Otros");
        check(GRUPOS.length == OTROS + 1, "un nombre por grupo");
        System.out.println("Categorias OK");
    }
    static void check(boolean ok, String m) { if (!ok) throw new AssertionError(m); }
}
