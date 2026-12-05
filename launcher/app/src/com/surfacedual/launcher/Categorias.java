package com.surfacedual.launcher;

import android.content.pm.ApplicationInfo;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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
            "com.crunchyroll.crunchyroid", "com.spotify.music", "com.google.android.youtube", "com.google.android.apps.youtube.music",
            "com.apple.atve.androidtv.appletv", "com.wbd.stream", "com.hbo.hbonow", "com.cbs.ca", "com.cbs.app", "com.hulu.plus",
            "com.peacocktv.peacockandroid", "tv.pluto.android");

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

    /**
     * Tarjetas de "Todo" con los grupos del dueño (5/12/2026: arrastrar una app a otra tarjeta y crear tarjetas con clic derecho).
     * Clave = "#i" (uno de GRUPOS) o el nombre de una tarjeta suya. grupos[i] = de() de la app i; movidas[i] = la clave a la que
     * la llevó el dueño o null. Salen las de GRUPOS con apps y las suyas aunque estén vacías (para soltar en ellas), estas antes
     * que "Otros". Devuelve clave -> índices de apps, en orden.
     */
    static LinkedHashMap<String, List<Integer>> tarjetas(int[] grupos, String[] movidas, List<String> suyas) {
        LinkedHashMap<String, List<Integer>> m = new LinkedHashMap<>();
        for (int g = 0; g < OTROS; g++) m.put("#" + g, new ArrayList<>());
        for (String n : suyas) m.putIfAbsent(n, new ArrayList<>());
        m.put("#" + OTROS, new ArrayList<>());
        for (int i = 0; i < grupos.length; i++) {
            String c = movidas[i];
            m.get(c != null && m.containsKey(c) ? c : "#" + grupos[i]).add(i);   // tarjeta borrada: vuelve a la suya
        }
        m.entrySet().removeIf(e -> e.getKey().startsWith("#") && e.getValue().isEmpty());
        return m;
    }

    public static void main(String[] x) {
        check(de("com.google.android.youtube", ApplicationInfo.CATEGORY_VIDEO, true) == STREAMING, "YouTube: streaming antes que Google");
        check(de("com.google.android.gm", ApplicationInfo.CATEGORY_PRODUCTIVITY, true) == GOOGLE, "Gmail: Google antes que la categoría");
        check(de("com.android.chrome", -1, true) == GOOGLE && de("com.android.vending", -1, true) == GOOGLE, "Chrome y Play");
        check(de("com.netflix.mediaclient", -1, false) == STREAMING, "Netflix sin categoría");
        check(de("com.apple.atve.androidtv.appletv", -1, false) == STREAMING && de("com.wbd.stream", -1, false) == STREAMING
                && de("com.cbs.ca", -1, false) == STREAMING, "Apple TV, HBO Max y Paramount+ (dueño, 5/12/2026)");
        check(de("a.juego", ApplicationInfo.CATEGORY_GAME, false) == JUEGOS && de("a.musica", ApplicationInfo.CATEGORY_AUDIO, false) == STREAMING, "juego y audio");
        check(de("a.red", ApplicationInfo.CATEGORY_SOCIAL, false) == REDES && de("a.doc", ApplicationInfo.CATEGORY_PRODUCTIVITY, false) == PRODUCTIVIDAD, "red y productividad");
        check(de("a.mapa", ApplicationInfo.CATEGORY_MAPS, false) == UTILIDADES && de("com.android.settings", -1, true) == UTILIDADES, "mapas y sistema");
        check(de("com.surfacedual.pruebadrm", -1, false) == OTROS && de("a.b", 99, false) == OTROS, "sin categoría: Otros");
        check(GRUPOS.length == OTROS + 1, "un nombre por grupo");
        LinkedHashMap<String, List<Integer>> t = tarjetas(new int[]{OTROS, STREAMING, OTROS}, new String[]{"#" + STREAMING, null, "Borrada"}, List.of("Mías"));
        check(new ArrayList<>(t.keySet()).equals(List.of("#" + STREAMING, "Mías", "#" + OTROS)), "orden: GRUPOS con apps, las suyas (vacías también) y Otros");
        check(t.get("#" + STREAMING).equals(List.of(0, 1)) && t.get("Mías").isEmpty() && t.get("#" + OTROS).equals(List.of(2)), "movida a Streaming; tarjeta borrada vuelve a la suya");
        System.out.println("Categorias OK");
    }
    static void check(boolean ok, String m) { if (!ok) throw new AssertionError(m); }
}
