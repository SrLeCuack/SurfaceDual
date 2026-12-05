package com.surfacedual.launcher;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

/**
 * Lógica pura (sin Android) de la barra de tareas del modo escritorio (Barra.java): apps ancladas, orden de los iconos
 * y texto del reloj. Autotest: java -ea -cp build_escritorio/clases com.surfacedual.launcher.Anclas
 */
final class Anclas {
    /** Paquete de una anclada guardada ("paquete/actividad", o solo el paquete). */
    static String paquete(String comp) { int i = comp.indexOf('/'); return i < 0 ? comp : comp.substring(0, i); }

    /** Lo guardado (una por línea) sin vacías ni repetidas por paquete. */
    static List<String> leer(String s) {
        List<String> l = new ArrayList<>();
        if (s != null) for (String c : s.split("\n")) if (!c.trim().isEmpty() && !contiene(l, paquete(c.trim()))) l.add(c.trim());
        return l;
    }

    static boolean contiene(List<String> ancladas, String pkg) {
        for (String c : ancladas) if (paquete(c).equals(pkg)) return true;
        return false;
    }

    /** Clic derecho "Anclar / Desanclar": si la app (por paquete) ya está se quita; si no, va al final, como en Windows. */
    static List<String> alternar(List<String> ancladas, String comp) {
        List<String> l = new ArrayList<>(ancladas);
        String p = paquete(comp);
        if (!l.removeIf(c -> paquete(c).equals(p))) l.add(comp);
        return l;
    }

    /** Pone la anclada de pkg delante de la de antes (null o no anclada = al final): arrastrar en la barra, como Windows (dueño, 5/12/2026). */
    static List<String> mover(List<String> ancladas, String pkg, String antes) {
        List<String> l = new ArrayList<>(ancladas);
        String c = null;
        for (String x : l) if (paquete(x).equals(pkg)) c = x;
        if (c == null) return l;
        l.remove(c);
        int i = l.size();
        for (int k = 0; k < l.size(); k++) if (paquete(l.get(k)).equals(antes)) { i = k; break; }
        l.add(i, c);
        return l;
    }

    /** "id:paquete[:1],..." del agente (la más reciente primero; ":1" = enfocada) -> paquete -> {id, enfocada}; lo mal formado se ignora. */
    static Map<String, int[]> tareas(String t) {
        Map<String, int[]> m = new LinkedHashMap<>();
        if (t != null) for (String e : t.split(",")) {
            String[] p = e.split(":");
            if (p.length < 2 || p.length > 3 || !p[0].matches("[0-9]{1,9}") || !p[1].matches("[A-Za-z0-9_.]+") || m.containsKey(p[1])) continue;
            m.put(p[1], new int[] { Integer.parseInt(p[0]), p.length == 3 && p[2].equals("1") ? 1 : 0 });
        }
        return m;
    }

    /** Orden estable de las abiertas (como Windows: no saltan al enfocarlas): las que siguen abiertas quedan en su sitio, las
     *  cerradas salen y las nuevas van al final, la más vieja primero (el agente las da de la más reciente a la más vieja). */
    static List<String> abiertas(List<String> antes, String tareas) {
        List<String> ahora = new ArrayList<>(tareas(tareas).keySet()), l = new ArrayList<>();
        for (String p : antes) if (ahora.contains(p)) l.add(p);
        for (int i = ahora.size() - 1; i >= 0; i--) if (!l.contains(ahora.get(i))) l.add(ahora.get(i));
        return l;
    }

    /** Un icono de la barra. tarea = -1 si no está abierta. comp solo en las ancladas. */
    static final class Icono {
        final String paquete, comp; final int tarea; final boolean enfocada;
        Icono(String paquete, String comp, int tarea, boolean enfocada) { this.paquete = paquete; this.comp = comp; this.tarea = tarea; this.enfocada = enfocada; }
        @Override public String toString() { return paquete + (comp != null ? "+" : "") + (tarea >= 0 ? ":" + tarea : "") + (enfocada ? "*" : ""); }
    }

    /** Lo que pinta la barra tras Inicio: las ancladas en su orden (abiertas o no) y después las abiertas sin anclar. */
    static List<Icono> barra(List<String> ancladas, List<String> orden, String tareas) {
        Map<String, int[]> t = tareas(tareas);
        List<Icono> l = new ArrayList<>();
        for (String c : ancladas) { int[] x = t.get(paquete(c)); l.add(new Icono(paquete(c), c, x == null ? -1 : x[0], x != null && x[1] == 1)); }
        for (String p : orden) { int[] x = t.get(p); if (x != null && !contiene(ancladas, p)) l.add(new Icono(p, null, x[0], x[1] == 1)); }
        return l;
    }

    /** Hora y fecha de la barra como Windows 11: "14:05" y "03/12/2026" (español) o "2:05 PM" y "12/3/2026" (inglés). */
    static String[] reloj(long ms, TimeZone zona, boolean h24, boolean es) {
        Calendar c = Calendar.getInstance(zona);
        c.setTimeInMillis(ms);
        int h = c.get(Calendar.HOUR_OF_DAY), m = c.get(Calendar.MINUTE), d = c.get(Calendar.DAY_OF_MONTH), mes = c.get(Calendar.MONTH) + 1, a = c.get(Calendar.YEAR);
        String hora = h24 ? h + ":" + dos(m) : (h % 12 == 0 ? 12 : h % 12) + ":" + dos(m) + (es ? (h < 12 ? " a. m." : " p. m.") : (h < 12 ? " AM" : " PM"));
        return new String[] { hora, es ? dos(d) + "/" + dos(mes) + "/" + a : mes + "/" + d + "/" + a };
    }

    static String dos(int n) { return n < 10 ? "0" + n : String.valueOf(n); }

    public static void main(String[] x) {
        List<String> a = leer("com.a/.A\n\ncom.b/.B\ncom.a/.Otra\n");
        check(a.equals(List.of("com.a/.A", "com.b/.B")), "leer sin vacías ni repetidas");
        check(alternar(a, "com.c/.C").equals(List.of("com.a/.A", "com.b/.B", "com.c/.C")), "anclar va al final");
        List<String> m = List.of("com.a/.A", "com.b/.B", "com.c/.C");
        check(mover(m, "com.c", "com.a").equals(List.of("com.c/.C", "com.a/.A", "com.b/.B")), "mover delante");
        check(mover(m, "com.a", null).equals(List.of("com.b/.B", "com.c/.C", "com.a/.A")) && mover(m, "com.a", "x").equals(mover(m, "com.a", null)), "mover al final");
        check(mover(m, "com.z", "com.a").equals(m) && mover(m, "com.b", "com.c").equals(m), "no anclada o mismo sitio: igual");
        check(alternar(a, "com.a/.Otra").equals(List.of("com.b/.B")), "desanclar por paquete");
        check(alternar(List.of(), "com.d").equals(List.of("com.d")) && paquete("com.d").equals("com.d"), "solo paquete");
        check(a.size() == 2, "no toca la original");

        check(tareas("39:com.x,7:com.y:1,bad,8:com.x,9:a b,1:z:2").keySet().equals(java.util.Set.of("com.x", "com.y", "z")), "tareas: mal formadas fuera");
        check(tareas("7:com.y:1").get("com.y")[1] == 1 && tareas("7:com.y").get("com.y")[1] == 0 && tareas("").isEmpty() && tareas(null).isEmpty(), "enfocada");
        check(abiertas(List.of(), "5:e,4:d").equals(List.of("d", "e")), "nuevas: la más vieja primero");
        check(abiertas(List.of("a", "b"), "3:c,2:b,1:a").equals(List.of("a", "b", "c")), "enfocar no reordena; nueva al final");
        check(abiertas(List.of("a", "b", "c"), "3:c,1:a").equals(List.of("a", "c")), "cerrada sale");
        check(abiertas(List.of("a"), "").isEmpty(), "sin tareas");

        String b = barra(List.of("x/.X", "a/.A"), List.of("a", "c"), "7:c:1,6:a").toString();
        check(b.equals("[x+, a+:6, c:7*]"), "ancladas primero (abiertas o no), luego abiertas sin anclar: " + b);
        check(barra(List.of(), List.of("c"), "").isEmpty(), "abierta ya cerrada no se pinta");

        TimeZone utc = TimeZone.getTimeZone("UTC");
        long t = 1796306700000L;   // 3/12/2026 14:05 UTC
        check(String.join("|", reloj(t, utc, true, true)).equals("14:05|03/12/2026"), "es 24 h: " + String.join("|", reloj(t, utc, true, true)));
        check(String.join("|", reloj(t, utc, false, false)).equals("2:05 PM|12/3/2026"), "en 12 h");
        check(reloj(t - 14 * 3600000L - 5 * 60000L, utc, false, false)[0].equals("12:00 AM"), "medianoche");
        check(reloj(t - 2 * 3600000L - 5 * 60000L, utc, false, true)[0].equals("12:00 p. m."), "mediodía es 12 h");
        check(reloj(t - 5 * 3600000L, utc, true, true)[0].equals("9:05"), "9:05 sin cero");
        check(reloj(t, TimeZone.getTimeZone("America/Mexico_City"), true, true)[0].equals("8:05"), "zona horaria");
        System.out.println("Anclas OK");
    }
    static void check(boolean ok, String m) { if (!ok) throw new AssertionError(m); }
}
