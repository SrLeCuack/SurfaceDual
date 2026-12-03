package com.surfacedual.launcher;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.ParcelFileDescriptor;
import android.print.PrintAttributes;
import android.print.PrinterCapabilitiesInfo;
import android.print.PrinterId;
import android.print.PrinterInfo;
import android.printservice.PrintJob;
import android.printservice.PrintService;
import android.printservice.PrinterDiscoverySession;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Imprimir con las impresoras de Windows. Windows manda la lista de impresoras al mostrar Android (agente -> OrdenPanel -> guardarLista);
 * al imprimir se deja el PDF y las opciones en /sdcard/.SurfaceDual/<id>/ (trabajo.pdf, trabajo.txt) y se pide al agente "imprimir <id>":
 * él los lleva a Intercambio (9P) y Windows imprime. "Hecho" = enviado a la cola de Windows (OrdenPanel -> resultado). Sin sondeo.
 * Se activa solo si el agente lo habilita (enabled_print_services). Diseño: F7/plan/integracion_implementacion.md §4.
 */
public class Imprimir extends PrintService {
    static final Map<String, PrintJob> enCurso = new ConcurrentHashMap<>();
    static volatile Sesion activa;
    // Reserva del canal (una orden por tipo hacia el agente y Windows): sobrevive a cancelar o vencer el PrintJob; se suelta con la respuesta de Windows,
    // al cancelar antes de salir, o a los 20 min (5 si falló la conexión) (tope por si Windows no contesta nunca).
    static final java.util.concurrent.atomic.AtomicReference<String> reserva = new java.util.concurrent.atomic.AtomicReference<>();
    static volatile long reservaHasta;
    static final long RESERVA_MS = 20 * 60000L;
    static void soltar(String id) { reserva.updateAndGet(a -> id.equals(a) ? null : a); }   // por contenido: compareAndSet compararía la identidad del String
    static volatile String enviada;   // id ya pedido al agente (ya no se puede retirar)
    static final long TOPE_PDF = 50L << 20;

    static List<String> lista(Context c) {
        List<String> r = new ArrayList<>();
        String s = c.getSharedPreferences("imprimir", Context.MODE_PRIVATE).getString("impresoras", "");
        for (String n : s.split("\n")) if (!n.isEmpty()) r.add(n);
        return r;
    }

    /** Del agente: nombres separados por salto de línea (la predeterminada primero). */
    static void guardarLista(Context c, String nombres) {
        if (nombres.length() > 4096 || nombres.equals(c.getSharedPreferences("imprimir", Context.MODE_PRIVATE).getString("impresoras", null))) return;   // igual que lo guardado: ni escritura ni nueva publicacion
        c.getSharedPreferences("imprimir", Context.MODE_PRIVATE).edit().putString("impresoras", nombres).apply();
        Sesion s = activa;
        if (s != null) s.publicar();
    }

    /** Del agente: "<id> ok|error" cuando Windows terminó de mandar el trabajo a su cola. */
    static void resultado(String dato) {
        String[] p = dato.split(" ");
        if (p.length != 2 || !p[0].matches("[0-9a-f]{12}")) return;
        soltar(p[0]);   // Windows ya terminó con este id, aunque el PrintJob se hubiera cancelado o vencido
        PrintJob j = enCurso.remove(p[0]);
        if (j == null) return;
        if (p[1].equals("ok")) j.complete(); else j.fail(Idioma.t("Windows no pudo imprimir", "Windows could not print"));
    }

    @Override protected PrinterDiscoverySession onCreatePrinterDiscoverySession() { return new Sesion(); }

    class Sesion extends PrinterDiscoverySession {
        @Override public void onStartPrinterDiscovery(List<PrinterId> prioritarias) { activa = this; publicar(); }
        @Override public void onStopPrinterDiscovery() { }
        @Override public void onValidatePrinters(List<PrinterId> ids) { publicar(); }
        @Override public void onStartPrinterStateTracking(PrinterId id) { }
        @Override public void onStopPrinterStateTracking(PrinterId id) { }
        @Override public void onDestroy() { if (activa == this) activa = null; }

        final java.util.Set<PrinterId> publicadas = new java.util.HashSet<>();

        void publicar() {
            List<PrinterInfo> l = new ArrayList<>();
            java.util.Set<PrinterId> ahora = new java.util.HashSet<>();
            for (String n : lista(Imprimir.this)) {
                PrinterId id = generatePrinterId(n); ahora.add(id);
                PrinterCapabilitiesInfo caps = new PrinterCapabilitiesInfo.Builder(id)
                        .addMediaSize(PrintAttributes.MediaSize.ISO_A4, true).addMediaSize(PrintAttributes.MediaSize.NA_LETTER, false)
                        .addResolution(new PrintAttributes.Resolution("r300", "300 dpi", 300, 300), true)
                        .setColorModes(PrintAttributes.COLOR_MODE_COLOR | PrintAttributes.COLOR_MODE_MONOCHROME, PrintAttributes.COLOR_MODE_COLOR)
                        .setDuplexModes(PrintAttributes.DUPLEX_MODE_NONE | PrintAttributes.DUPLEX_MODE_LONG_EDGE, PrintAttributes.DUPLEX_MODE_NONE)
                        .setMinMargins(new PrintAttributes.Margins(0, 0, 0, 0)).build();
                l.add(new PrinterInfo.Builder(id, n, PrinterInfo.STATUS_IDLE).setCapabilities(caps).build());
            }
            List<PrinterId> fuera = new ArrayList<>(publicadas); fuera.removeAll(ahora);   // la impresora que se quito en Windows deja de ofrecerse
            if (!fuera.isEmpty()) removePrinters(fuera);
            publicadas.clear(); publicadas.addAll(ahora);
            addPrinters(l);
        }
    }

    static final android.os.Handler principal = new android.os.Handler(android.os.Looper.getMainLooper());

    @Override protected void onRequestCancelPrintJob(PrintJob job) {
        enCurso.entrySet().removeIf(e -> { if (!e.getValue().getId().equals(job.getId())) return false; borrar(new File("/sdcard/.SurfaceDual", e.getKey())); if (!e.getKey().equals(enviada)) soltar(e.getKey()); return true; });   // la reserva solo se suelta si aún no salió hacia Windows   // si ya salio hacia Windows no se puede retirar de su cola: queda cancelado en Android y su carpeta se borra
        job.cancel();
    }

    // PrintJob solo se toca en el hilo principal (el del servicio); el hilo trabajador hace la E/S y devuelve el resultado con post().
    @Override protected void onPrintJobQueued(PrintJob job) {
        // Un trabajo a la vez: el canal con el agente y con Windows guarda UNA orden por tipo, dos seguidas se pisarian.
        if (reserva.get() != null && android.os.SystemClock.elapsedRealtime() < reservaHasta) { job.fail(Idioma.t("Ya hay una impresión en curso", "A print job is already in progress")); return; }
        job.start();
        final String id = idNuevo(), nombre = job.getInfo().getPrinterId().getLocalId();
        final PrintAttributes a = job.getInfo().getAttributes();
        final String txt = "impresora=" + nombre.replace("\n", " ") + "\ncopias=" + Math.max(1, Math.min(99, job.getInfo().getCopies()))
                + "\ncolor=" + (a != null && a.getColorMode() == PrintAttributes.COLOR_MODE_MONOCHROME ? "0" : "1")
                + "\nduplex=" + (a != null && a.getDuplexMode() != PrintAttributes.DUPLEX_MODE_NONE ? "1" : "0") + "\n";
        final ParcelFileDescriptor pfd;
        try { pfd = job.getDocument().getData(); } catch (Exception e) { job.fail(Idioma.t("No se pudo leer el documento", "Could not read the document")); return; }
        if (pfd == null) { job.fail(Idioma.t("No se pudo leer el documento", "Could not read the document")); return; }
        reserva.set(id); reservaHasta = android.os.SystemClock.elapsedRealtime() + RESERVA_MS; enCurso.put(id, job);   // reservado desde ya (hilo principal): ningun otro trabajo entra mientras este copia, espera y responde
        new Thread(() -> {
            File d = new File("/sdcard/.SurfaceDual", id);
            String error = null;
            try {
                if (!d.mkdirs()) throw new java.io.IOException("sin carpeta");
                try (ParcelFileDescriptor f = pfd; FileInputStream in = new FileInputStream(f.getFileDescriptor()); FileOutputStream out = new FileOutputStream(new File(d, "trabajo.pdf"))) {
                    byte[] b = new byte[65536]; long n = 0; int k;
                    while ((k = in.read(b)) > 0) { n += k; if (n > TOPE_PDF) throw new java.io.IOException("PDF demasiado grande"); out.write(b, 0, k); }
                }
                try (FileOutputStream t = new FileOutputStream(new File(d, "trabajo.txt"))) { t.write(txt.getBytes("UTF-8")); }
            } catch (Exception e) { error = Idioma.t("No se pudo preparar el trabajo", "Could not prepare the job"); try { pfd.close(); } catch (Exception x) { } }
            final String fallo = error;
            principal.post(() -> {
                if (fallo != null || job.isCancelled()) { enCurso.remove(id); soltar(id); borrar(d); if (fallo != null) job.fail(fallo); return; }   // cancelado mientras se copiaba: no sale
                // un solo plazo por trabajo (no sondeo): si Windows no contesta en 10 min, falla con mensaje y no queda "en curso" para siempre
                principal.postDelayed(() -> { if (enCurso.remove(id) != null) { borrar(d); job.fail(Idioma.t("Windows no respondió", "Windows did not answer")); } }, 600000);   // sin respuesta: el PDF tampoco se queda en Android
                enviada = id;
                Inicio.peticionAgente(Imprimir.this, "imprimir " + id, null, () -> { if (id.equals(reserva.get())) reservaHasta = Math.min(reservaHasta, android.os.SystemClock.elapsedRealtime() + 300000); if (enCurso.remove(id) != null) {   // shortcut: tras un fallo la orden pudo llegar (la confirmación puede fallar tras enviarla): la reserva se acorta a 5 min, no se suelta; afinar si el agente caído molesta
                     borrar(d); job.fail(Idioma.t("Sin conexión con Windows", "No connection to Windows")); } });
            });
        }).start();
    }

    static void borrar(File d) { File[] f = d.listFiles(); if (f != null) for (File x : f) x.delete(); d.delete(); }

    static String idNuevo() {
        byte[] b = new byte[6]; new SecureRandom().nextBytes(b);
        StringBuilder r = new StringBuilder(); for (byte x : b) r.append(String.format("%02x", x)); return r.toString();
    }
}
