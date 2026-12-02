// Aviso de versión nueva (pedido del usuario 30/11): al entrar a Android, una sola consulta a GitHub por sesión de Android,
// en segundo plano y después del arranque; el panel rápido y el menú del icono la piden a mano. "Actualizar ahora" descarga
// el zip, lo compara con el SHA256 que publica GitHub (campo digest del asset) y abre su instalador\Actualizar.cmd (pide UAC).
// Sin red o ante cualquier error, la consulta automática no muestra nada. Sin sondeos ni reintentos.
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Threading;
using System.Windows.Forms;

static partial class Bandeja
{
    const string Api = "https://api.github.com/repos/SrLeCuack/SurfaceDual/releases/latest";
    const string Descargas = "https://github.com/SrLeCuack/SurfaceDual/releases/download/";   // frontera de confianza: solo de aquí
    internal static string VersionInstalada = LeerVersion();
    static string LeerVersion() { try { return File.ReadAllLines(Path.Combine(F2, "..", "instalador", "version.txt"))[0].Trim(); } catch (Exception) { return "?"; } }
    static Control ui;            // hilo de la interfaz (Main)
    static NotifyIcon aviso;      // globo "Descargando…" (null en las pruebas)
    static string pruebaJson;     // /probar-actualizacion: JSON local en vez de la API, y no ejecuta Actualizar.cmd
    static long ultimaAuto;       // DateTime.UtcNow.Ticks de la última consulta automática (0 = ninguna en esta Bandeja)
    static int esperando;         // 1 = ya hay una consulta automática en espera
    static int actualizando;      // 1 = ya hay una descarga en marcha
    static string Txt(Dictionary<string, object> d, string k) { object v; return d != null && d.TryGetValue(k, out v) ? v as string : null; }
    static void EnUi(Action a) { try { ui.BeginInvoke(a); } catch (Exception) { } }

    // Al arrancar la Bandeja: borra las carpetas que dejaron actualizaciones anteriores, solo las de este nombre exacto y
    // terminadas: con la marca instalador\actualizado.txt, que actualizar.ps1 borra al empezar y escribe al acabar bien, y de
    // hace más de 10 min (su ventana puede seguir abierta en "pulse Intro"). Una pendiente, en curso o que pide repetir
    // Actualizar.cmd no la tiene y no se toca. Primero se renombra (atómico; falla si está en uso) y luego se borra: un borrado a
    // medias queda como SurfaceDual-borrar-* y se termina la vez siguiente (revisión Codex/Gemini).
    static void LimpiarDescargas()
    {
        string t = Path.GetTempPath();
        foreach (string c in Directory.GetDirectories(t, "SurfaceDual-v*"))
        {
            var m = System.Text.RegularExpressions.Regex.Match(Path.GetFileName(c), @"^SurfaceDual-v\d+(\.\d+)+-([0-9a-f]{32})$");
            var marca = new FileInfo(Path.Combine(c, "x", "instalador", "actualizado.txt"));
            if (m.Success && marca.Exists && marca.LastWriteTimeUtc < DateTime.UtcNow.AddMinutes(-10))
                try { Directory.Move(c, Path.Combine(t, "SurfaceDual-borrar-" + m.Groups[2].Value)); } catch (Exception ex) { Trace.WriteLine("limpiar: " + ex.Message); }
        }
        foreach (string c in Directory.GetDirectories(t, "SurfaceDual-borrar-*"))
            if (System.Text.RegularExpressions.Regex.IsMatch(Path.GetFileName(c), @"^SurfaceDual-borrar-[0-9a-f]{32}$"))
                try { Directory.Delete(c, true); } catch (Exception ex) { Trace.WriteLine("limpiar: " + ex.Message); }
    }

    static void BuscarActualizacion(bool manual)
    {
        new Thread(() =>
        {
          try   // una excepción sin atrapar en este hilo cerraría la Bandeja
          {
            if (!manual && pruebaJson == null)
            {
                if (Interlocked.Exchange(ref esperando, 1) == 1) return;   // entrar y salir rápido no apila hilos
                try
                {
                    Thread.Sleep(60000);   // Android ya está usable: la consulta no compite con su arranque (~10 s)
                    // Sesión de Android = un arranque de la VM (encendida hace < 5 min) o la primera vez en esta Bandeja; reanudar no cuenta.
                    ulong on = MsEncendida();
                    if (on == 0 || on > 300000 && ultimaAuto != 0 || DateTime.UtcNow.Ticks - ultimaAuto < TimeSpan.TicksPerMinute * 10) return;
                    // shortcut: sin identidad de arranque de la VM (no se verificó si OnTimeInMilliseconds cuenta la pausa); peor caso, una consulta de más al reanudar o ninguna en un 2.º arranque < 10 min
                    ultimaAuto = DateTime.UtcNow.Ticks;
                }
                finally { esperando = 0; }
            }
            LimpiarDescargas();   // también aquí: la Bandeja que reabre actualizar.ps1 arranca antes de los 10 min
            var d = Consultar();
            Version nueva = null, actual;
            string tag = Txt(d, "tag_name");
            if (tag == null || !Version.TryParse(tag.TrimStart('v'), out nueva) || !Version.TryParse(VersionInstalada, out actual))
            {
                if (manual) Avisar(d == null ? Idioma.T("No se pudo comprobar\nNo hay conexión con GitHub. Revise su internet y vuelva a intentarlo.", "Could not check\nNo connection to GitHub. Check your internet and try again.")
                    : Idioma.T("No se pudo comprobar\nGitHub no dio una respuesta válida (puede haber límite de consultas). Inténtelo más tarde.", "Could not check\nGitHub did not give a valid answer (it may be rate-limiting). Try again later."));
                return;
            }
            if (nueva <= actual)
            {
                if (manual) Avisar(Idioma.T("Todo al día\nTiene la última versión (" + VersionInstalada + ").", "Up to date\nYou have the latest version (" + VersionInstalada + ")."));
                return;
            }
            string v = nueva.ToString(), texto = Idioma.T("Nueva versión " + v + " de Surface Dual", "New Surface Dual version " + v) + "\n" + Novedades(Txt(d, "body") ?? "") +
                Idioma.T("\nAl actualizar, Android queda en pausa; sus apps y datos se conservan.", "\nWhile updating, Android is paused; your apps and data are kept.");
            EnUi(() => Pregunta.Mostrar("Surface Dual", texto, Idioma.T("Actualizar ahora", "Update now"), Idioma.T("Más tarde", "Later"),
                (si, _) => { if (si) Actualizar(d, tag); }, true));   // "Más tarde" no guarda nada: vuelve a avisar en la próxima sesión
          }
          catch (Exception ex) { Trace.WriteLine("BuscarActualizacion: " + ex.Message); }
        }) { IsBackground = true }.Start();
    }

    // Milisegundos que lleva encendida la VM de Android (0 si está apagada o falla WMI).
    static ulong MsEncendida()
    {
        try
        {
            using (var s = new System.Management.ManagementObjectSearcher(@"root\virtualization\v2",
                "SELECT OnTimeInMilliseconds FROM Msvm_ComputerSystem WHERE ElementName='SurfaceDualAndroid'"))
            using (var c = s.Get())
                foreach (System.Management.ManagementObject o in c) using (o) return Convert.ToUInt64(o["OnTimeInMilliseconds"]);
        }
        catch (Exception ex) { Trace.WriteLine("MsEncendida: " + ex.Message); }
        return 0;
    }

    static HttpWebRequest Pedir(string url, int ms)
    {
        ServicePointManager.SecurityProtocol = SecurityProtocolType.Tls12;   // compilado sin app.config: con SystemDefault la descarga falló (medido 30/11); GitHub pide TLS 1.2+
        var q = (HttpWebRequest)WebRequest.Create(url);
        q.UserAgent = "SurfaceDual-Updater"; q.Timeout = q.ReadWriteTimeout = ms;
        return q;
    }

    static Dictionary<string, object> Consultar()   // null = sin red o respuesta rara
    {
        try
        {
            string json;
            if (pruebaJson != null) json = File.ReadAllText(pruebaJson);
            else
            {
                var q = Pedir(Api, 8000); q.Accept = "application/vnd.github+json";
                using (var r = q.GetResponse()) using (var s = new StreamReader(r.GetResponseStream())) json = s.ReadToEnd();
            }
            return new System.Web.Script.Serialization.JavaScriptSerializer { MaxJsonLength = 1 << 24 }.Deserialize<Dictionary<string, object>>(json);
        }
        catch (Exception ex) { Trace.WriteLine("actualizar: " + ex.Message); return null; }
    }

    // Las notas van "- **inglés** … / **español** …": de cada viñeta, el titular en negrita del idioma del usuario.
    static string Novedades(string notas)
    {
        var l = new List<string>();
        foreach (string linea in notas.Replace("\r", "").Split('\n'))
        {
            string t = linea.Trim();
            if (!t.StartsWith("- ") || l.Count == 8) continue;
            int i = t.IndexOf(" / ");
            if (i > 2) t = Idioma.En ? t.Substring(2, i - 2) : t.Substring(i + 3);
            int a = t.IndexOf("**"), b = a < 0 ? -1 : t.IndexOf("**", a + 2);
            t = (b > a ? t.Substring(a + 2, b - a - 2) : t.TrimStart('-', ' ')).Replace("`", "").Trim().TrimEnd('.', ':');
            l.Add("• " + (t.Length > 110 ? t.Substring(0, 110) + "…" : t));
        }
        return string.Join("\n", l);
    }

    static void Actualizar(Dictionary<string, object> d, string tag)
    {
        if (Interlocked.Exchange(ref actualizando, 1) == 1) return;   // dos "Actualizar ahora" seguidos: una sola descarga
        new Thread(() =>
        {
            string dir = Path.Combine(Path.GetTempPath(), "SurfaceDual-" + tag + "-" + Guid.NewGuid().ToString("N"));
            try
            {
                string nombre = "SurfaceDual-" + tag.TrimStart('v') + ".zip", url = null, digest = null;
                foreach (object o in (System.Collections.IEnumerable)d["assets"])
                {
                    var x = o as Dictionary<string, object>;
                    if (x != null && x["name"] as string == nombre) { url = x["browser_download_url"] as string; digest = x.ContainsKey("digest") ? x["digest"] as string : null; }
                }
                if (url != Descargas + tag + "/" + nombre) throw new Exception(Idioma.T("el paquete no viene de github.com/SrLeCuack/SurfaceDual", "the package does not come from github.com/SrLeCuack/SurfaceDual"));
                if (digest == null || !digest.StartsWith("sha256:")) throw new Exception(Idioma.T("GitHub no publica la huella SHA256 del paquete", "GitHub does not publish the package's SHA256"));
                EnUi(() => { if (aviso != null) aviso.ShowBalloonTip(5000, "Surface Dual", Idioma.T("Descargando la versión " + tag.TrimStart('v') + "…", "Downloading version " + tag.TrimStart('v') + "…"), ToolTipIcon.Info); });
                Directory.CreateDirectory(dir);
                string zip = Path.Combine(dir, nombre), destino = Path.Combine(dir, "x");
                using (var r = Pedir(url, 30000).GetResponse())
                {   // la redirección de GitHub va a su almacén de assets: solo HTTPS y solo GitHub (el SHA256 cubre el contenido)
                    if (r.ResponseUri.Scheme != "https" || !(r.ResponseUri.Host == "github.com" || r.ResponseUri.Host.EndsWith(".githubusercontent.com")) || r.ContentLength > 1L << 29)
                        throw new Exception(Idioma.T("descarga desde un sitio o de un tamaño inesperado", "download from an unexpected site or size"));
                    var buf = new byte[1 << 16]; long total = 0;
                    using (var s = r.GetResponseStream()) using (var f = File.Create(zip))
                        for (int n; (n = s.Read(buf, 0, buf.Length)) > 0; f.Write(buf, 0, n))
                            if ((total += n) > 1L << 29) throw new Exception(Idioma.T("descarga demasiado grande", "download too large"));   // sin Content-Length también
                }
                string h;
                using (var f = File.OpenRead(zip)) using (var sha = System.Security.Cryptography.SHA256.Create()) h = BitConverter.ToString(sha.ComputeHash(f)).Replace("-", "");
                if (!string.Equals(h, digest.Substring(7), StringComparison.OrdinalIgnoreCase)) throw new Exception(Idioma.T("la descarga no coincide con la huella SHA256 de GitHub", "the download does not match GitHub's SHA256"));
                System.IO.Compression.ZipFile.ExtractToDirectory(zip, destino);   // rechaza entradas que salen del destino
                File.Delete(zip);   // la carpeta descomprimida queda en %TEMP% (la usa Actualizar.cmd mientras copia)
                string cmd = Path.Combine(destino, "instalador", "Actualizar.cmd");
                if (!File.Exists(cmd)) throw new Exception(Idioma.T("el paquete no trae instalador\\Actualizar.cmd", "the package has no instalador\\Actualizar.cmd"));
                if (pruebaJson != null) { Console.WriteLine("PRUEBA OK sha256=" + h + " listo=" + cmd); Avisar("PRUEBA\nVerificado y descomprimido; no se ejecuta.\n" + cmd); return; }
                bool admin = new System.Security.Principal.WindowsPrincipal(System.Security.Principal.WindowsIdentity.GetCurrent()).IsInRole(System.Security.Principal.WindowsBuiltInRole.Administrator);   // con admin actualizar.ps1 no relanza: su ventana debe verse
                // Sin la consola cruda de Actualizar.cmd: actualizar.ps1 oculto; la ventana con los pasos sale ya elevada, tras el permiso de Windows.
                EnUi(() => { if (aviso != null) aviso.ShowBalloonTip(15000, "Surface Dual", admin ? Idioma.T("Descargado y verificado. Se abre una ventana con los pasos de la actualización.", "Downloaded and verified. A window with the update steps will open.") : Idioma.T("Descargado y verificado. Windows va a pedir permiso: pulse «Sí» para terminar de actualizar.", "Downloaded and verified. Windows will ask for permission: press \"Yes\" to finish updating."), ToolTipIcon.Info); });
                using (var p = Process.Start(new ProcessStartInfo("powershell.exe", "-NoProfile -ExecutionPolicy Bypass " + (admin ? "" : "-WindowStyle Hidden ") + "-File \"" + Path.Combine(Path.GetDirectoryName(cmd), "actualizar.ps1") + "\"")
                    { UseShellExecute = false, CreateNoWindow = !admin, WorkingDirectory = Path.GetDirectoryName(cmd) }))
                {   // el lanzador sale 0 en cuanto pide el permiso; otro código = falló antes de cambiar nada (p. ej. "no instalado")
                    p.WaitForExit();
                    if (p.ExitCode == 4) { try { Directory.Delete(dir, true); } catch (Exception) { } Avisar(Idioma.T("Actualización cancelada\nNo se dio el permiso de Windows y no se cambió nada. Puede actualizar cuando quiera desde el menú del icono.", "Update cancelled\nPermission was not given and nothing was changed. You can update whenever you like from the icon menu.")); return; }
                    if (p.ExitCode != 0) throw new Exception("actualizar.ps1 terminó con código " + p.ExitCode + " (ejecute " + cmd + " a mano para ver el motivo)");
                }
            }
            catch (Exception ex)
            {
                try { Directory.Delete(dir, true); } catch (Exception) { }
                string det = Path.Combine(Path.GetTempPath(), "surfacedual_error_" + Guid.NewGuid().ToString("N") + ".txt");
                try { File.WriteAllText(det, DateTime.Now.ToString("o") + " actualizar: " + ex + "\r\n"); } catch (Exception) { det = null; }
                Avisar(Idioma.T("No se pudo terminar la actualización\nSus apps y datos de Android no se tocan. Repita la actualización más tarde; si sigue igual, pulse «Ver detalles» y envíenos ese archivo.",
                    "Could not finish the update\nYour Android apps and data are untouched. Try again later; if it keeps happening, press \"See details\" and send us that file."), det);
            }
            finally { actualizando = 0; }
        }) { IsBackground = true }.Start();
    }
}
