package com.surfacedual.launcher;

/**
 * Lógica pura (sin Android) del selector de apps de tres dedos (Paneles.selector, F7/plan/selector_apps.md). Los huecos
 * son las apps de Recientes (la más reciente primero); empezando en el inicio hay un hueco 0 invisible = quedarse.
 * "pasos" llega acumulado del visor (+1 derecha, -1 izquierda) y da la vuelta, como Alt+Tab y Alt+Mayús+Tab.
 * Autotest: java -cp build_nuevo/clases com.surfacedual.launcher.Selector
 */
final class Selector {
    /** App marcada (índice de la lista) o -1 si no se marca ninguna (en el inicio, en el punto de partida). */
    static int marcada(int pasos, int apps, boolean desdeInicio) {
        int n = apps + (desdeInicio ? 1 : 0);
        if (apps == 0) return -1;
        int h = Math.floorMod(pasos, n);
        return desdeInicio ? h - 1 : h;
    }

    /** App que se abre al soltar, o -1: en el punto de partida (la app de delante o el inicio) soltar no cambia nada. */
    static int alSoltar(int pasos, int apps, boolean desdeInicio) {
        int m = marcada(pasos, apps, desdeInicio);
        return !desdeInicio && m == 0 ? -1 : m;
    }

    public static void main(String[] a) {
        check(marcada(0, 3, false) == 0 && alSoltar(0, 3, false) == -1, "en una app: parte de ella, soltar = nada");
        check(marcada(1, 3, false) == 1 && alSoltar(1, 3, false) == 1, "derecha = la anterior");
        check(marcada(-1, 3, false) == 2, "izquierda da la vuelta (la más vieja)");
        check(marcada(3, 3, false) == 0 && alSoltar(3, 3, false) == -1, "vuelta completa = cancelar");
        check(marcada(0, 3, true) == -1 && alSoltar(0, 3, true) == -1, "inicio: nada marcado");
        check(marcada(1, 3, true) == 0 && alSoltar(1, 3, true) == 0, "inicio, derecha = la última app");
        check(marcada(-1, 3, true) == 2, "inicio, izquierda = la más vieja");
        check(marcada(4, 3, true) == -1, "inicio, vuelta completa = nada");
        check(marcada(5, 0, true) == -1 && alSoltar(-2, 0, false) == -1, "sin apps");
        check(alSoltar(1, 1, false) == -1, "una sola app delante: no hay otra");
        System.out.println("Selector OK");
    }
    static void check(boolean ok, String m) { if (!ok) throw new AssertionError(m); }
}
