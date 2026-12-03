package com.surfacedual.launcher;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;
import java.util.List;

// Proveedor de solo lectura para el portapapeles de imágenes y archivos de Windows: sirve /sdcard/.SurfaceDual/<id>/<nombre>
// (lo copia el ayudante del agente, uid shell). Sin AndroidX: ContentProvider del SDK. content://com.surfacedual.launcher.intercambio/<id>/<nombre>
// NO exportado, con concesión por URI: el clip lo pone este mismo launcher (poner), y Android da la lectura solo a la app que pega.
// El ayudante del agente (uid shell) copia los archivos y pide el clip por OrdenPanel (extra "clip" = "img|files <id>").
public class Intercambio extends ContentProvider {
    static final File BASE = new File("/sdcard/.SurfaceDual");

    @Override public boolean onCreate() {
        new Thread(() -> limpiar(BASE)).start();   // lo de más de 24 h; solo al arrancar el launcher, sin temporizador
        return true;
    }

    // Clip de imágenes/archivos de Windows: URIs de este proveedor; sin burbuja "copiado" de SystemUI (copia remota).
    static void poner(android.content.Context c, boolean imagen, String id) {
        File[] fs = new File(BASE, id).listFiles();
        if (fs == null || !id.matches("[0-9a-f]{12}")) return;
        java.util.Arrays.sort(fs);
        java.util.List<Uri> us = new java.util.ArrayList<>();
        java.util.LinkedHashSet<String> mimes = new java.util.LinkedHashSet<>();
        for (File f : fs) {
            Uri u = new Uri.Builder().scheme("content").authority("com.surfacedual.launcher.intercambio").appendPath(id).appendPath(f.getName()).build();
            if (archivo(u) == null) continue;
            String m = imagen ? "image/png" : java.net.URLConnection.guessContentTypeFromName(f.getName());
            mimes.add(m == null ? "application/octet-stream" : m);
            us.add(u);
        }
        if (us.isEmpty()) return;
        android.content.ClipData cd = new android.content.ClipData("Windows", mimes.toArray(new String[0]), new android.content.ClipData.Item(us.get(0)));
        for (int i = 1; i < us.size(); i++) cd.addItem(new android.content.ClipData.Item(us.get(i)));
        publicar(c, cd);
    }

    // Texto de Windows (base64 UTF-8). El agente ya validó el tamaño.
    static void ponerTexto(android.content.Context c, String b64) {
        try { publicar(c, android.content.ClipData.newPlainText("Windows", new String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT), java.nio.charset.StandardCharsets.UTF_8))); }
        catch (IllegalArgumentException e) { }
    }

    private static void publicar(android.content.Context c, android.content.ClipData cd) {
        android.os.PersistableBundle extra = new android.os.PersistableBundle();
        extra.putBoolean("sd.remoto", true);   // el agente no lo devuelve a Windows como copia de Android
        extra.putBoolean("com.android.systemui.SUPPRESS_CLIPBOARD_OVERLAY", true);   // copia remota: sin la burbuja "copiado"
        cd.getDescription().setExtras(extra);
        c.getSystemService(android.content.ClipboardManager.class).setPrimaryClip(cd);
    }

    static void limpiar(File base) {
        File[] ids = base.listFiles();
        if (ids == null) return;
        for (File d : ids) {
            if (System.currentTimeMillis() - d.lastModified() < 24L * 3600 * 1000) continue;
            File[] fs = d.listFiles();
            if (fs != null) for (File f : fs) f.delete();
            d.delete();
        }
    }

    // null si el URI no es <id de 12 hex>/<nombre sin separadores> dentro de BASE.
    static File archivo(Uri u) {
        List<String> s = u.getPathSegments();
        if (s.size() != 2 || !s.get(0).matches("[0-9a-f]{12}")) return null;
        String n = s.get(1);
        if (n.isEmpty() || n.equals(".") || n.equals("..") || n.indexOf('/') >= 0 || n.indexOf('\\') >= 0) return null;
        try {
            File f = new File(new File(BASE, s.get(0)), n).getCanonicalFile();
            return f.getPath().startsWith(BASE.getCanonicalPath() + "/") && f.isFile() ? f : null;
        } catch (java.io.IOException e) { return null; }
    }

    @Override public ParcelFileDescriptor openFile(Uri u, String modo) throws FileNotFoundException {
        File f = "r".equals(modo) ? archivo(u) : null;
        if (f == null) throw new FileNotFoundException();
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri u, String[] cols, String sel, String[] args, String orden) {
        File f = archivo(u);
        if (f == null) return null;
        MatrixCursor c = new MatrixCursor(new String[] { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE });
        c.addRow(new Object[] { f.getName(), f.length() });
        return c;
    }

    @Override public String getType(Uri u) {
        File f = archivo(u);
        String m = f == null ? null : java.net.URLConnection.guessContentTypeFromName(f.getName());
        return m == null ? "application/octet-stream" : m;
    }

    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
}
