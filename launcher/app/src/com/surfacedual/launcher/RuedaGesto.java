package com.surfacedual.launcher;

/**
 * Logica pura (sin Android) del desplazamiento de dos dedos del trackpad como gesto del inicio. Trabaja en "muescas"
 * (AXIS_VSCROLL/HSCROLL, 1 = una muesca) convertidas al equivalente del dedo: dy menor que 0 = dedos hacia arriba, dx menor
 * que 0 = dedos hacia la izquierda. Un gesto = una racha de eventos sin hueco mayor de HUECO ms (la inercia de Windows es
 * parte de ella). Autotest: java -cp build_scroll/clases com.surfacedual.launcher.RuedaGesto
 */
final class RuedaGesto {
    static final long HUECO = 160;      // ms sin eventos = gesto nuevo
    static final long REFRACTARIO = 400;
    static final float SLOP = .25f;     // muescas para fijar el eje (el "slop" del dedo)
    static final float CAJON = 1f;      // muescas verticales para abrir/cerrar el cajon (64 dp del dedo)
    static final float PAGINA = 1.5f;   // muescas laterales (≈3 mm) para cambiar de pagina o abrir Discover sin esperar al fin de la racha
    static final int SIN = 0, VERT = 1, HORIZ = 2;
    static final int PASAR = 0, ESPERAR = 1, ABRIR = 2, CERRAR = 3, PAGINAR = 4, TRAGAR = 5;

    int eje; float ax, ay, cx, cy; long ultimo = -1; boolean usado;

    /** Android: VSCROLL positivo = contenido hacia abajo (dedos abajo con el sentido de Windows); HSCROLL positivo = a la derecha (dedos a la izquierda). */
    static float dy(float vscroll, boolean invertir) { return invertir ? -vscroll : vscroll; }
    static float dx(float hscroll, boolean invertir) { return invertir ? hscroll : -hscroll; }

    /**
     * Empieza un gesto si paso el hueco o si los dedos dan la vuelta o cambian de eje (SLOP seguido fuera del eje fijado: la
     * inercia de Windows nunca lo hace; medido, F7/plan/dos_dedos_fiable.md). Devuelve si es nuevo.
     */
    boolean nuevo(long t, float dx, float dy) {
        float de = eje == VERT ? dy : dx, dp = eje == VERT ? dx : dy, s = eje == VERT ? ay : ax;
        // Tras disparar, solo la vuelta corta (un dedo que se curva al final no dispara otra cosa en el mismo trazo).
        boolean fuera = eje != SIN && (de * s < 0 || !usado && Math.abs(dp) > 2 * Math.abs(de));
        if (fuera) { cx += dx; cy += dy; } else cx = cy = 0;
        boolean vuelta = Math.abs(cx) + Math.abs(cy) >= SLOP;
        boolean n = ultimo < 0 || vuelta || t - ultimo > (usado ? REFRACTARIO : HUECO);   // tras abrir/cerrar, la cola de inercia no empieza otro gesto
        if (n) {
            ax = vuelta ? cx - dx : 0; ay = vuelta ? cy - dy : 0;   // lo ya hecho fuera del eje cuenta para el gesto nuevo (sumar le anade este evento)
            eje = SIN; usado = false; cx = cy = 0;
        }
        ultimo = t;
        return n;
    }

    /** PAGINAR: una vez por gesto, al pasar PAGINA muescas laterales; el resto (inercia) se traga. */
    boolean pasaPagina() {
        if (usado || Math.abs(ax) < PAGINA) return false;
        usado = true;
        return true;
    }

    /** Suma el evento y fija el eje en cuanto uno domina 1,5 veces al otro tras superar el slop; despues no cambia. */
    int sumar(float dx, float dy) {
        ax += dx; ay += dy;
        if (eje == SIN && Math.max(Math.abs(ax), Math.abs(ay)) >= SLOP) {
            if (Math.abs(ay) > Math.abs(ax) * 1.5f) eje = VERT;
            else if (Math.abs(ax) > Math.abs(ay) * 1.5f) eje = HORIZ;
            else if (Math.max(Math.abs(ax), Math.abs(ay)) >= 3 * SLOP) eje = Math.abs(ay) >= Math.abs(ax) ? VERT : HORIZ;   // diagonal: gana el mayor
        }
        return eje;
    }

    /**
     * Que hacer con el gesto una vez fijado el eje (se decide al fijarlo, igual que con el dedo).
     * enCajon: cajon abierto; enDiscover: pagina propia de Discover; listaArriba: la lista del cajon no sube mas;
     * pageDesplaza: en el inicio hay algo que aun se desplaza hacia abajo; carrilPuede: el carril admite ese sentido.
     */
    static int decidir(int eje, float ay, boolean enCajon, boolean enDiscover, boolean listaArriba,
                       boolean pageDesplaza, boolean carrilPuede) {
        if (eje == SIN) return ESPERAR;
        if (eje == VERT) {
            if (enCajon) return ay > 0 && listaArriba ? CERRAR : PASAR;
            return ay < 0 && !enDiscover && !pageDesplaza ? ABRIR : PASAR;
        }
        if (enCajon) return TRAGAR;
        return carrilPuede ? PAGINAR : PASAR;
    }

    /** Para ABRIR/CERRAR: dispara una sola vez por gesto al pasar CAJON (la inercia no abre y cierra). */
    boolean dispara(boolean arriba) {
        if (usado || (arriba ? -ay : ay) < CAJON) return false;
        usado = true;
        return true;
    }

    public static void main(String[] a) {
        RuedaGesto g = new RuedaGesto();
        // signo: Windows natural, dedos arriba = VSCROLL negativo = dy negativo; con direccion invertida, al reves
        check(dy(-1, false) < 0 && dx(1, false) < 0 && dy(-1, true) > 0 && dx(1, true) > 0, "signos");
        check(g.nuevo(0, 0, 0) && !g.nuevo(100, 0, 0) && g.nuevo(300, 0, 0), "hueco");
        g.nuevo(1000, 0, 0); check(g.sumar(.1f, -.1f) == SIN, "bajo slop");
        check(g.sumar(.05f, -.3f) == VERT, "vertical"); check(g.sumar(2, 0) == VERT, "eje fijo");
        g.nuevo(2000, 0, 0); check(g.sumar(.3f, .25f) == SIN, "diagonal espera"); check(g.sumar(.5f, 0) == HORIZ, "horizontal");
        check(decidir(VERT, -1, false, false, false, false, false) == ABRIR, "arriba abre");
        check(decidir(VERT, -1, false, true, false, false, false) == PASAR, "Discover vertical = scroll");
        check(decidir(VERT, -1, false, false, false, true, false) == PASAR, "pagina con scroll");
        check(decidir(VERT, 1, false, false, false, false, false) == PASAR, "abajo en el inicio");
        check(decidir(VERT, 1, true, false, true, false, false) == CERRAR, "cajon arriba del todo, abajo, cierra");
        check(decidir(VERT, 1, true, false, false, false, false) == PASAR, "cajon con lista por subir");
        check(decidir(VERT, -1, true, false, true, false, false) == PASAR, "cajon hacia arriba = scroll");
        check(decidir(HORIZ, -1, false, false, false, false, true) == PAGINAR, "lateral pagina");
        check(decidir(HORIZ, -1, false, true, false, false, true) == PAGINAR, "Discover lateral vuelve");
        check(decidir(HORIZ, -1, true, false, false, false, true) == TRAGAR, "cajon lateral nada");
        check(decidir(HORIZ, -1, false, false, false, false, false) == PASAR, "sin pagina");
        check(decidir(SIN, 0, false, false, false, false, false) == ESPERAR, "sin eje");
        // un cambio por gesto: la inercia (misma racha) no repite
        g.nuevo(5000, 0, 0); g.sumar(0, -.6f); check(!g.dispara(true), "aun no"); g.sumar(0, -.6f);
        check(g.dispara(true) && !g.dispara(true), "dispara una vez");
        check(!g.nuevo(5100, 0, 0), "inercia = misma racha"); g.sumar(0, -2f); check(!g.dispara(true), "inercia no repite");
        check(!g.nuevo(5400, 0, 0), "refractario tras disparar"); check(g.nuevo(5900, 0, 0), "hueco"); g.sumar(0, -2); check(g.dispara(true), "gesto nuevo");
        g.nuevo(9000, 0, 0); g.sumar(0, -.3f); g.sumar(0, 1.6f); check(!g.dispara(true) && g.dispara(false), "sentido contrario no dispara el otro");
        g.nuevo(20000, 0, 0); g.sumar(.2f, .2f); check(g.eje == SIN, "diagonal fina espera"); check(g.sumar(.6f, .6f) == VERT, "diagonal: gana el mayor");
        // dar la vuelta = gesto nuevo aunque no haya hueco (abrir y cerrar seguidos; Discover y volver)
        g.nuevo(30000, 0, -1.2f); g.sumar(0, -1.2f); check(g.eje == VERT && g.dispara(true), "abre");
        check(!g.nuevo(30050, 0, -.3f), "inercia sigue"); g.sumar(0, -.3f);
        check(!g.nuevo(30100, 0, .1f), "un poco al reves aun no"); g.sumar(0, .1f);
        check(g.nuevo(30120, 0, .2f), "la vuelta empieza otro"); g.sumar(0, .2f);
        check(Math.abs(g.ay - .3f) < 1e-4 && g.eje == VERT && !g.usado, "lleva lo hecho al reves");
        g.sumar(0, .8f); check(g.dispara(false), "cierra a la primera");
        g.nuevo(40000, 1, 0); g.sumar(1, 0); check(!g.pasaPagina(), "1 muesca aun no pagina"); g.sumar(.6f, 0); check(g.eje == HORIZ && g.pasaPagina() && !g.pasaPagina(), "pagina una vez");
        check(!g.nuevo(40050, .5f, 0), "inercia lateral misma racha"); g.sumar(.5f, 0); check(!g.pasaPagina(), "inercia no pagina");
        check(!g.nuevo(40080, -.2f, 0) && g.nuevo(40100, -.1f, 0), "vuelta lateral"); g.sumar(-.1f, 0); check(Math.abs(g.ax + .3f) < 1e-4, "suma al reves");
        g.nuevo(50000, 0, -.5f); g.sumar(0, -.5f); check(!g.nuevo(50010, .02f, -.1f) && g.cx == 0, "temblor lateral no corta");
        check(!g.nuevo(50020, .15f, 0) && g.nuevo(50030, .15f, 0), "de vertical a lateral sin hueco = otro gesto"); check(g.sumar(.15f, 0) == HORIZ, "ya lateral");
        g.nuevo(60000, 2, 0); g.sumar(2, 0); check(g.pasaPagina(), "pagina");
        check(!g.nuevo(60010, 0, -.2f) && !g.nuevo(60020, 0, -.2f), "tras paginar, curvarse hacia arriba no empieza otro gesto (no abre el cajón)");
        System.out.println("RuedaGesto OK");
    }
    static void check(boolean ok, String m) { if (!ok) throw new AssertionError(m); }
}
