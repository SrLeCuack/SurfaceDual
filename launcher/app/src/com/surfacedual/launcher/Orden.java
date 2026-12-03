package com.surfacedual.launcher;

import java.util.ArrayList;
import java.util.List;

/**
 * Lógica pura (sin Android) de reordenar: el inicio, el cajón y el interior de una carpeta usan la misma regla.
 * Autotest: java -cp build_nuevo/clases com.surfacedual.launcher.Orden
 */
final class Orden {
    /** Quita "a" y lo vuelve a poner antes (o después) de "destino"; sin destino (null o que no está), al final. */
    static List<String> colocar(List<String> ids, String a, String destino, boolean despues) {
        List<String> l = new ArrayList<>(ids);
        l.removeIf(a::equals);
        int i = destino == null ? -1 : l.indexOf(destino);
        l.add(i < 0 ? l.size() : i + (despues ? 1 : 0), a);
        return l;
    }

    /** Lista del cajón (apps sueltas y nombres de carpeta) con cada carpeta abierta en su sitio: la ventana de apps. */
    @SuppressWarnings("unchecked")
    static <T> List<T> aplanar(List<Object> items, java.util.Map<String, List<T>> carpetas) {
        List<T> r = new ArrayList<>();
        for (Object o : items) {
            if (!(o instanceof String)) r.add((T) o);
            else if (carpetas.get(o) != null) r.addAll(carpetas.get(o));
        }
        return r;
    }

    public static void main(String[] x) {
        List<String> c = List.of("crunchyroll", "mihon", "netflix", "youtube");
        check(colocar(c, "netflix", "crunchyroll", false).equals(List.of("netflix", "crunchyroll", "mihon", "youtube")), "Netflix antes que Crunchyroll");
        check(colocar(c, "crunchyroll", "netflix", true).equals(List.of("mihon", "netflix", "crunchyroll", "youtube")), "después");
        check(colocar(c, "crunchyroll", "youtube", true).equals(List.of("mihon", "netflix", "youtube", "crunchyroll")), "al final por destino");
        check(colocar(c, "mihon", null, false).equals(List.of("crunchyroll", "netflix", "youtube", "mihon")), "hueco = al final");
        check(colocar(c, "mihon", "nada", true).equals(List.of("crunchyroll", "netflix", "youtube", "mihon")), "destino que no está");
        check(colocar(c, "mihon", "mihon", false).equals(List.of("crunchyroll", "netflix", "youtube", "mihon")), "sobre sí misma no se pierde");
        check(colocar(c, "nueva", "mihon", false).equals(List.of("crunchyroll", "nueva", "mihon", "netflix", "youtube")), "nueva entra");
        check(colocar(List.of("a", "b", "a"), "a", "b", true).equals(List.of("b", "a")), "sin duplicados");
        check(c.size() == 4, "no toca la original");
        java.util.Map<String, List<Integer>> cs = java.util.Map.of("Juegos", List.of(7, 8));
        check(aplanar(new ArrayList<>(List.of(1, "Juegos", 2, "Vacia")), cs).equals(List.of(1, 7, 8, 2)), "carpeta abierta en su sitio");
        System.out.println("Orden OK");
    }
    static void check(boolean ok, String m) { if (!ok) throw new AssertionError(m); }
}
