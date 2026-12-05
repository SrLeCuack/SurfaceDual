package com.surfacedual.launcher;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Orden del agente (gestos que detecta el visor): --es cual qs|noti|recientes|cajon. La misma orden otra vez cierra.
 * Pruebas desde adb (sin pellizco real): --es cual editar|ajustes|fondo|widgets abre eso en el inicio.
 * Modo lectura desde adb: --es lectura on|off.
 * Prueba desde adb: --es tareas "39:com.android.settings,34:com.android.vending" sustituye la lista del agente.
 * Modo escritorio (agente, §4 de modo_escritorio_diseno.md): --es escritorio on|off pone o quita la barra de tareas; en
 * tareas, ":1" tras el paquete marca la enfocada ("39:com.android.settings:1,34:com.android.vending").
 * Diseños de acoplamiento (agente, Snap.java): --es snap "mostrar,<taskId>[,clic]" | "mover,x,y" | "soltar,x,y" | "ocultar".
 */
public class OrdenPanel extends BroadcastReceiver {
    static final String VENTANA_APPS = "com.surfacedual.launcher.VENTANA_APPS";   // ventana de apps; la misma orden otra vez la cierra
    static final String SELECTOR = "com.surfacedual.launcher.SELECTOR";   // tres dedos a los lados: --es fase empezar|mover|soltar|cancelar [--ei pasos N]
    static final String PELLIZCO = "com.surfacedual.launcher.PELLIZCO";   // pellizco del trackpad: --ef escala E (menor que 1 = juntar)
    @Override public void onReceive(Context c, Intent i) {
        String cual = i.getStringExtra("cual"), tareas = i.getStringExtra("tareas"), isla = i.getStringExtra("isla");
        // Del agente: "mic|cam <paquete> 1|0" (micrófono/cámara en uso) y "volwin" (el volumen lo cambió Windows: sin aviso).
        if (isla != null && IslaOyente.activo != null) IslaOyente.activo.delAgente(isla);
        String linea = i.getStringExtra("linea");   // mantener la línea de abajo (visor): crece, se suelta o se abre Circle to Search
        if (linea != null && linea.matches("mantener|suelta|disparo")) Borde.de(c).lineaGesto(linea);
        if (tareas != null && tareas.matches("([0-9]+:[A-Za-z0-9_.]+(:[01])?(,[0-9]+:[A-Za-z0-9_.]+(:[01])?)*)?")) {
            Paneles.ultimasTareas = Paneles.sinMarca(tareas);   // Recientes y el selector usan "tarea:paquete"
            Barra.delAgente(tareas);
        }
        String escritorio = i.getStringExtra("escritorio");
        if (escritorio != null && escritorio.matches("on|off")) { Barra.anuncios++; Barra.modo(c, escritorio.equals("on")); }
        String snap = i.getStringExtra("snap");
        if (snap != null && snap.matches("mostrar,[0-9]{1,9}(,clic)?|(mover|soltar),[0-9]{1,5},[0-9]{1,5}|ocultar")) Snap.orden(c, snap);
        String lectura = i.getStringExtra("lectura");   // modo lectura por adb (medición): --es lectura on|off, el mismo camino que el botón
        if (lectura != null && lectura.matches("on|off")) Inicio.peticionAgente(c, "lectura " + lectura, null, null);
        String continuar = i.getStringExtra("continuar");   // "Continuar aqui": URL que Windows tenia abierto (el agente ya lo validó)
        if (continuar != null) Continuar.mostrar(c, continuar);
        String clip = i.getStringExtra("clip");   // portapapeles de Windows ya copiado a /sdcard/.SurfaceDual/<id>: "img|files <id>"
        if (clip != null && clip.matches("(img|files) [0-9a-f]{12}")) Intercambio.poner(c, clip.startsWith("img"), clip.substring(clip.indexOf(' ') + 1));
        String cliptxt = i.getStringExtra("cliptxt");   // texto de Windows (base64), por el mismo camino y orden que las imagenes
        if (cliptxt != null && cliptxt.length() < 1_500_000) Intercambio.ponerTexto(c, cliptxt);
        String impresoras = i.getStringExtra("impresoras"), impreso = i.getStringExtra("impreso");   // imprimir: lista de Windows y resultado de un trabajo
        if (impresoras != null) Imprimir.guardarLista(c, impresoras);
        if (impreso != null) Imprimir.resultado(impreso);
        String fase = i.getStringExtra("fase");
        if (SELECTOR.equals(i.getAction()) && fase != null && fase.matches("empezar|mover|soltar|cancelar"))
            Paneles.de(c).selector(fase, i.getIntExtra("pasos", 0));
        if (PELLIZCO.equals(i.getAction()) && i.getFloatExtra("escala", 1f) < 1f && Inicio.instancia != null) Inicio.instancia.pellizcar();
        // Discover de Google abierto: el scroll del trackpad iría a su ventana (suposición sin medir); el agente lo cierra con esto.
        if ("cerrar".equals(i.getStringExtra("discover")) && Inicio.instancia != null) Inicio.instancia.discover.cerrarSuperposicion();
        if (VENTANA_APPS.equals(i.getAction())) Paneles.de(c).alternar("apps");   // visor: tres dedos o tecla Windows en el inicio
        else if (cual != null && cual.matches("qs|noti|recientes|cajon|apps|calendario")) Paneles.de(c).alternar(cual);
        else if (cual != null && cual.matches("editar|ajustes|fondo|widgets"))
            { Inicio.panelPedido = cual; c.startActivity(new Intent(c, Inicio.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
    }
}
