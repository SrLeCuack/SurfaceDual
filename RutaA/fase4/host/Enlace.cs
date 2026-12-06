using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Management;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
using System.Windows.Forms;
using Windows.Devices.Radios;

public static class Enlace
{
    public static readonly object Cerrojo = new object();
    static bool activo;
    public static bool Activo
    {
        get { lock (Cerrojo) return activo; }
        set { lock (Cerrojo) activo = value; }
    }
    static BateriaCompartida bateria;
    static PortapapelesCompartido portapapeles;

    // En el hilo de la ventana (el portapapeles exige STA). El espejo del nombre del Wi-Fi no aplica (Ethernet en la VM).
    public static void Iniciar(Func<string> ip)
    {
        ControlesCompartidos.RestaurarAhorro();   // si el Visor murió con el umbral de ahorro cambiado
        Application.ApplicationExit += (s, e) => ControlesCompartidos.RestaurarAhorro();
        portapapeles = new PortapapelesCompartido();
        GiroCompartido.Iniciar();
        ControlesCompartidos.Iniciar(ip);
        bateria = new BateriaCompartida();
    }

    public static void Mostrado(bool si)
    {
        lock (Cerrojo) activo = si;
        GiroCompartido.Mostrado(si);
        ControlesCompartidos.Ubicacion(null);   // la ubicación de Windows solo corre con Android delante
        ControlesCompartidos.Brillo(si);
        if (si)
            // Fuera del hilo de la ventana: Republicar hace WMI de brillo, volumen y batería (30-400 ms medidos en Cambiar).
            ThreadPool.QueueUserWorkItem(_ =>
            {
                bool a; lock (Cerrojo) a = activo; if (!a) return;   // ya oculto otra vez: nada que publicar
                ControlesCompartidos.Republicar();
                ControlesCompartidos.Enviar("despierta", "1");   // vuelve de la pausa: el agente corta las conexiones de push muertas
            });
        else ControlesCompartidos.RestaurarAhorro();   // el ahorro que pidió Android no sigue en modo Windows
    }
}

// Carpeta de intercambio (portapapeles de imagenes y archivos, impresion, "continuar"): %LOCALAPPDATA%\SurfaceDual\intercambio\<id>\...
// La comparte HvCarpetas con Android como recurso "Intercambio" (fuera de OneDrive y sin vigilar). El id (12 hex al azar) es lo unico
// que viaja por el canal de lineas ("clipimg <id>", "clipfiles <id>"). Todo lo que viene de Android se trata como no fiable:
// id con formato fijo, nombres de una sola pieza, sin enlaces ni carpetas, con topes de numero y tamano. Nunca se ejecuta nada.
static class Intercambio
{
    public static string Dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "SurfaceDual", "intercambio");
    public const long TopeImagen = 20L << 20, TopeArchivos = 50L << 20; public const int MaxArchivos = 20;
    static readonly System.Text.RegularExpressions.Regex hex = new System.Text.RegularExpressions.Regex("^[0-9a-f]{12}$");
    public static bool IdValido(string id) { return id != null && hex.IsMatch(id); }
    public static string NuevoId()
    {
        var b = new byte[6]; using (var r = System.Security.Cryptography.RandomNumberGenerator.Create()) r.GetBytes(b);
        return BitConverter.ToString(b).Replace("-", "").ToLowerInvariant();
    }
    // Un archivo normal: ni carpeta ni enlace/union.
    internal static bool Normal(string ruta) { try { var a = File.GetAttributes(ruta); return (a & (FileAttributes.Directory | FileAttributes.ReparsePoint)) == 0; } catch (Exception) { return false; } }
    public static bool NombreOk(string n)
    {
        return !string.IsNullOrEmpty(n) && n.Length <= 200 && n == Path.GetFileName(n) && n.IndexOfAny(Path.GetInvalidFileNameChars()) < 0
            && n != "." && n != ".." && !n.EndsWith(".") && !n.EndsWith(" ") && !n.Contains(":");
    }
    public static string Carpeta(string id) { return Path.Combine(Dir, id); }

    // Windows -> Android. Devuelven el id o null (demasiado grande, no se pudo, ya no esta).
    public static string GuardarImagen(System.Drawing.Image img)
    {
        var id = NuevoId(); var d = Carpeta(id); var f = Path.Combine(d, "clip.png");
        try
        {
            Directory.CreateDirectory(d);
            using (var s = new MemoryStream()) { img.Save(s, System.Drawing.Imaging.ImageFormat.Png); if (s.Length > TopeImagen) { Trace.WriteLine("clip: imagen demasiado grande"); Borrar(d); return null; } File.WriteAllBytes(f, s.ToArray()); }
            return id;
        }
        catch (Exception e) { Trace.WriteLine("clip: " + e.Message); Borrar(d); return null; }
    }
    public static string GuardarArchivos(System.Collections.Specialized.StringCollection lista)
    {
        var id = NuevoId(); var d = Carpeta(id); long total = 0;
        try
        {
            if (lista.Count == 0 || lista.Count > MaxArchivos) return null;
            foreach (string o in lista) { if (!Normal(o) || !NombreOk(Path.GetFileName(o))) return null; total += new FileInfo(o).Length; }
            if (total > TopeArchivos) { Trace.WriteLine("clip: archivos demasiado grandes"); return null; }
            Directory.CreateDirectory(d);
            foreach (string o in lista) File.Copy(o, Path.Combine(d, Path.GetFileName(o)));   // nombres repetidos: File.Copy falla y se descarta todo
            return id;
        }
        catch (Exception e) { Trace.WriteLine("clip: " + e.Message); Borrar(d); return null; }
    }

    // Android -> Windows. Imagen: se copia a memoria (el archivo queda libre); archivos: lista ordenada validada.
    public static System.Drawing.Image LeerImagen(string id)
    {
        try
        {
            var f = Path.Combine(Carpeta(id), "clip.png");
            if (!IdValido(id) || !Normal(f)) return null;
            byte[] b; int n = 0, k;   // un solo acceso y lectura acotada: nunca se reserva mas de TopeImagen + 1
            using (var fs = File.OpenRead(f)) { b = new byte[(int)Math.Min(fs.Length, TopeImagen + 1)]; while (n < b.Length && (k = fs.Read(b, n, b.Length - n)) > 0) n += k; if (n != b.Length) return null; }
            if (b.Length > TopeImagen) return null;
            using (var s = new MemoryStream(b)) using (var i = System.Drawing.Image.FromStream(s)) return (long)i.Width * i.Height > 50000000L ? null : new System.Drawing.Bitmap(i);   // 50 Mpx: una imagen comprimida pequena no puede pedir GB
        }
        catch (Exception) { return null; }
    }
    public static System.Collections.Specialized.StringCollection LeerArchivos(string id)
    {
        try
        {
            if (!IdValido(id)) return null;
            var r = new System.Collections.Specialized.StringCollection(); long total = 0;
            int vistos = 0;
            foreach (var f in Directory.EnumerateFiles(Carpeta(id)))
            {
                if (++vistos > MaxArchivos) return null;
                if (!Normal(f) || !NombreOk(Path.GetFileName(f))) continue;
                total += new FileInfo(f).Length; r.Add(f);
                if (r.Count > MaxArchivos || total > TopeArchivos) return null;
            }
            return r.Count == 0 ? null : r;
        }
        catch (Exception) { return null; }
    }

    internal static void Borrar(string d) { try { Directory.Delete(d, true); } catch (Exception) { } }
    // Lo de mas de 24 h, salvo lo que el portapapeles aun referencia (conservar). Se llama solo al compartir algo nuevo: sin temporizador.
    public static void Limpiar(string conservar)
    {
        try
        {
            foreach (var d in Directory.GetDirectories(Dir))
                if (IdValido(Path.GetFileName(d)) && Path.GetFileName(d) != conservar && DateTime.UtcNow - Directory.GetLastWriteTimeUtc(d) > TimeSpan.FromHours(24)) Borrar(d);
        }
        catch (Exception) { }
    }

    public static int Autoprueba()
    {
        var viejo = Dir; Dir = Path.Combine(Path.GetTempPath(), "sd_interc_" + NuevoId());
        try
        {
            if (!IdValido("0123456789ab") || IdValido("0123456789AB") || IdValido("../../etc") || IdValido("0123456789a") || IdValido(null)) return Fallo("id");
            if (!NombreOk("a b.txt") || NombreOk("..\\x") || NombreOk("a/b") || NombreOk("x:y") || NombreOk("fin.") || NombreOk("")) return Fallo("nombre");
            Directory.CreateDirectory(Dir);
            using (var b = new System.Drawing.Bitmap(8, 8)) { var id = GuardarImagen(b); if (id == null || LeerImagen(id) == null || LeerImagen("../x") != null) return Fallo("imagen"); }
            var o = Path.Combine(Dir, "origen.txt"); File.WriteAllText(o, "hola");
            var l = new System.Collections.Specialized.StringCollection(); l.Add(o);
            var ia = GuardarArchivos(l); var r = LeerArchivos(ia);
            if (ia == null || r == null || r.Count != 1 || Path.GetFileName(r[0]) != "origen.txt") return Fallo("archivos");
            var l2 = new System.Collections.Specialized.StringCollection(); l2.Add(Dir);   // una carpeta: se rechaza
            if (GuardarArchivos(l2) != null) return Fallo("carpeta");
            Directory.SetLastWriteTimeUtc(Carpeta(ia), DateTime.UtcNow.AddHours(-30)); Limpiar(null);
            if (Directory.Exists(Carpeta(ia))) return Fallo("limpieza");
            Console.WriteLine("intercambio: OK"); return 0;
        }
        finally { Borrar(Dir); Dir = viejo; }
    }
    static int Fallo(string q) { Console.WriteLine("intercambio: FALLO " + q); return 1; }
}

// "Continuar aqui" (Windows -> Android): al quitar el teclado, si lo de delante es una pagina de Edge/Chrome/Brave (no privada),
// el launcher de Android enseña 30 s una pastilla "Continuar: dominio" que la abre con un toque. Opt-in (HKCU\Software\SurfaceDual\ContinuarAqui = 1).
// El URL va en Intercambio\<id>\url.txt y por el canal solo "continuar <id>". Sin sondeo: una lectura UI Automation por cambio, fuera del hilo de la ventana.
// shortcut: la barra se busca por la clase "OmniboxViewViews" de Chromium; sin accesibilidad activa o si cambia, no se ofrece nada (la via fiable es una extension, v2).
static class ContinuarAqui
{
    [DllImport("user32.dll")] static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] static extern uint GetWindowThreadProcessId(IntPtr h, out uint pid);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern int GetWindowText(IntPtr h, StringBuilder s, int n);
    static readonly string[] navegadores = { "msedge", "chrome", "brave" };
    static readonly System.Text.RegularExpressions.Regex privada = new System.Text.RegularExpressions.Regex("inprivate|inc[oó]gnito|private|privad", System.Text.RegularExpressions.RegexOptions.IgnoreCase);
    static readonly System.Text.RegularExpressions.Regex sinEsquema = new System.Text.RegularExpressions.Regex(@"^[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)*\.[A-Za-z]{2,}(:\d{1,5})?([/?#]\S*)?$");
    // El URL puede llevar un secreto (enlace magico, token): si el nombre de un parametro lo sugiere, no se ofrece. shortcut: heuristica por nombre; no ve un token en la ruta.
    static readonly System.Text.RegularExpressions.Regex secreto = new System.Text.RegularExpressions.Regex(@"[?&#;](access_?token|id_?token|token|api_?key|key|secret|pass(word)?|auth|sig(nature)?|session|sid|code|otp|jwt|reset)=", System.Text.RegularExpressions.RegexOptions.IgnoreCase);
    static string pendiente; static long inicio, pendInicio; static int gen; static System.Threading.Timer plazoOferta;   // gen: cada cambio de teclado invalida lo anterior   // id listo para enviar al conectar; inicio: Stopwatch del cambio (los 30 s cuentan desde ahi, no desde que acabe UIA)

    const int PlazoMs = 10000;   // la oferta sale en <= 10 s desde el cambio; la pastilla de Android dura 20 s: <= 30 s en total

    static bool Activo() { return Microsoft.Win32.Registry.GetValue(@"HKEY_CURRENT_USER\Software\SurfaceDual", "ContinuarAqui", "") as string == "1"; }

    // En el hilo de la ventana ANTES de mostrar el Visor: solo anota la ventana de delante (microsegundos).
    // Cada cambio de teclado invalida lo anterior; solo al quitarlo se captura la ventana.
    public static IntPtr Anotar(bool captura) { lock (typeof(ContinuarAqui)) { gen++; Descartar(); } if (!captura || !Activo()) return IntPtr.Zero; inicio = System.Diagnostics.Stopwatch.GetTimestamp(); return GetForegroundWindow(); }

    // Con el lock tomado: la oferta pendiente se olvida y su url.txt se borra (no se queda el URL en el disco si nadie lo recoge).
    static void Descartar()
    {
        if (pendiente != null) Intercambio.Borrar(Intercambio.Carpeta(pendiente));
        pendiente = null;
    }

    public static void Ofrecer(IntPtr h)
    {
        if (h == IntPtr.Zero) return;
        int g; lock (typeof(ContinuarAqui)) g = gen;
        long ini = inicio;
        ThreadPool.QueueUserWorkItem(_ =>
        {
            string d = null;   // para borrar lo escrito a medias si algo falla
            try
            {
                var url = Leer(h); if (url == null) return;
                var id = Intercambio.NuevoId(); d = Intercambio.Carpeta(id); Directory.CreateDirectory(d);
                File.WriteAllText(Path.Combine(d, "url.txt"), url, new UTF8Encoding(false));
                Intercambio.Limpiar(id);
                lock (typeof(ContinuarAqui))
                {
                    if (g != gen) { Intercambio.Borrar(d); return; }   // hubo otro cambio mientras se leia: esta oferta ya no vale
                    pendiente = id; pendInicio = ini;
                    if (plazoOferta != null) plazoOferta.Dispose();
                    plazoOferta = new System.Threading.Timer(_ => { lock (typeof(ContinuarAqui)) if (pendiente == id) Descartar(); }, null, PlazoMs + 3000, Timeout.Infinite);   // un disparo: si nadie la recoge, se borra
                }
                Publicar();
            }
            catch (Exception e) { Trace.WriteLine("continuar: " + e.Message); if (d != null) Intercambio.Borrar(d); }
        });
    }

    // Al conectar con el agente ("listo") y justo tras leer: si hay un id fresco (< 30 s) se manda una vez.
    public static void Publicar()
    {
        string id;
        lock (typeof(ContinuarAqui)) { if (pendiente == null || (System.Diagnostics.Stopwatch.GetTimestamp() - pendInicio) / (System.Diagnostics.Stopwatch.Frequency / 1000) > PlazoMs) { Descartar(); return; } id = pendiente; }
        ControlesCompartidos.Enviar("continuar", id);
    }

    // http(s) completo y razonable, o null. Chromium muestra la barra sin "https://": se completa si parece un dominio.
    public static string UrlValida(string s)
    {
        if (s == null) return null;
        s = s.Trim();
        if (s.Length == 0 || s.Length > 2000) return null;
        foreach (var ch in s) if (ch <= ' ' || ch == 0x7f) return null;
        if (s.IndexOf("://", StringComparison.Ordinal) < 0) { if (!sinEsquema.IsMatch(s)) return null; s = "https://" + s; }
        Uri u;
        if (!Uri.TryCreate(s, UriKind.Absolute, out u) || (u.Scheme != "http" && u.Scheme != "https") || string.IsNullOrEmpty(u.Host)) return null;
        if (u.UserInfo.Length > 0 || !Publico(u) || secreto.IsMatch(Uri.UnescapeDataString(u.Query + u.Fragment))) return null;   // nombres decodificados: ?%74oken= tambien cuenta   // sin credenciales en el URL ni destinos locales o de la red de casa
        return u.AbsoluteUri;
    }

    // Solo nombres con punto (dominios) o IP publicas: localhost, intranet, .local y rangos privados no se ofrecen.
    static bool Publico(Uri u)
    {
        var h = u.IdnHost.ToLowerInvariant().TrimEnd('.');   // impresora.local. es el mismo nombre
        System.Net.IPAddress ip;
        if (System.Net.IPAddress.TryParse(h.Trim('[', ']'), out ip))
        {
            if (ip.IsIPv4MappedToIPv6) ip = ip.MapToIPv4();   // ::ffff:192.168.1.5 es 192.168.1.5
            if (System.Net.IPAddress.IsLoopback(ip) || ip.IsIPv6LinkLocal || ip.IsIPv6SiteLocal || (ip.AddressFamily == System.Net.Sockets.AddressFamily.InterNetworkV6 && (ip.GetAddressBytes()[0] & 0xfe) == 0xfc)) return false;   // fc00::/7: red local IPv6
            var b = ip.GetAddressBytes();
            return b.Length != 4 || !(b[0] == 10 || b[0] == 127 || b[0] == 0 || (b[0] == 172 && b[1] >= 16 && b[1] <= 31) || (b[0] == 192 && b[1] == 168) || (b[0] == 169 && b[1] == 254) || (b[0] == 100 && b[1] >= 64 && b[1] <= 127));
        }
        return h.IndexOf('.') > 0 && !h.EndsWith(".local") && !h.EndsWith(".localhost") && !h.EndsWith(".internal") && !h.EndsWith(".lan") && !h.EndsWith(".home") && !h.EndsWith(".corp");
    }

    static string Leer(IntPtr h)
    {
        uint pid; GetWindowThreadProcessId(h, out pid);
        using (var p = Process.GetProcessById((int)pid)) if (Array.IndexOf(navegadores, p.ProcessName.ToLowerInvariant()) < 0) return null;
        var t = new StringBuilder(512); int nt = GetWindowText(h, t, 512);
        if (nt <= 0 || nt >= 511) return null;   // titulo vacio o truncado: no se sabe si es privado, no se ofrece
        if (privada.IsMatch(t.ToString())) return null;   // InPrivate / Incognito: nunca se ofrece
        var raiz = System.Windows.Automation.AutomationElement.FromHandle(h);
        var e = raiz.FindFirst(System.Windows.Automation.TreeScope.Descendants,
            new System.Windows.Automation.PropertyCondition(System.Windows.Automation.AutomationElement.ClassNameProperty, "OmniboxViewViews"));
        object vp;
        if (e == null || !e.TryGetCurrentPattern(System.Windows.Automation.ValuePattern.Pattern, out vp)) return null;
        return UrlValida(((System.Windows.Automation.ValuePattern)vp).Current.Value);
    }

    public static int Autoprueba()
    {
        Func<string, string> v = UrlValida;
        if (v("https://example.com/a?b=1") != "https://example.com/a?b=1" || v("example.com/x") != "https://example.com/x" || v("  http://a.org ") != "http://a.org/") return 1;
        if (v("javascript:alert(1)") != null || v("file:///c:/x") != null || v("edge://settings") != null || v("hola mundo") != null || v("cats funny") != null || v("") != null || v(null) != null) return 2;
        if (v("https://u:p@x.com/") != null || v("http://localhost:8080/") != null || v("http://192.168.1.5/") != null || v("http://nas/") != null || v("http://impresora.local/") != null || v("http://8.8.8.8/") != "http://8.8.8.8/") return 4;
        if (v("https://x.com/\n") != "https://x.com/" || v("https://x.com/a b") != null || v("https://" + new string('a', 2100)) != null) return 3;
        if (v("https://x.com/p?access_token=abc") != null || v("https://x.com/p?a=1&code=9") != null || v("https://x.com/#token=1") != null || v("https://x.com/p?q=ok&page=2") == null || v("https://x.com/p?%74oken=abc") != null || v("http://[fd00::1]/") != null || v("http://[::ffff:192.168.1.5]/") != null || v("http://impresora.local./") != null) return 5;
        Console.WriteLine("continuar: OK"); return 0;
    }
}

// Imprimir desde Android con las impresoras de Windows. El PrintService del launcher deja el PDF y las opciones en Intercambio\<id>\
// (trabajo.pdf, trabajo.txt: impresora=, copias=, color=0|1, duplex=0|1) y Windows recibe solo "imprimir <id>". Cada pagina se rasteriza con
// Windows.Data.Pdf (del sistema, ARM64) a 300 ppp, UNA a la vez, y va a la cola con System.Drawing.Printing. "Impreso" = enviado a la cola.
// Solo se imprime en impresoras instaladas (la lista la publica este mismo codigo), con tope de paginas, copias y tamano. El PDF es del invitado: no se ejecuta nada.
// shortcut: v1 sin bandejas, grapado ni papel distinto de A4/Letter del controlador; subir si se pide.
static class Impresion
{
    const int MaxPaginas = 300, Ppp = 300;
    static string listaId, listaTxt; static long listaMs; static readonly object cerrojoLista = new object();   // listaMs: ultima enumeracion del spooler
    const int PlazoPdfMs = 30000;   // shortcut: Windows.Data.Pdf corre en este proceso (no aislado): el plazo no lo aborta, solo suelta el trabajo; subir a un proceso aparte si un PDF malicioso importa

    // Al mostrar Android: lista de impresoras (la predeterminada primero) en Intercambio\<id>\impresoras.txt; solo se escribe si cambia.
    public static void Publicar()
    {
        ThreadPool.QueueUserWorkItem(_ =>   // enumerar el spooler puede tardar: fuera del hilo del enlace
        {
            try
            {
                lock (cerrojoLista) if (listaId != null && Stopwatch.GetTimestamp() / (Stopwatch.Frequency / 1000) - listaMs < 60000 && Directory.Exists(Intercambio.Carpeta(listaId))) { ControlesCompartidos.Enviar("impresoras", listaId); return; }   // cambios de modo seguidos: sin volver a enumerar el spooler
                var nombres = new List<string>(); string pred = new System.Drawing.Printing.PrinterSettings().PrinterName;
                foreach (string n in System.Drawing.Printing.PrinterSettings.InstalledPrinters)
                    if (n.Length > 0 && n.Length <= 100 && n.IndexOfAny(new[] { '\n', '\r', '|', '=' }) < 0 && nombres.Count < 20 && !Interactiva(n)) nombres.Add(n);
                if (nombres.Count == 0) return;
                if (nombres.Remove(pred)) nombres.Insert(0, pred);
                var txt = string.Join("\n", nombres);
                string id;
                lock (cerrojoLista)
                {
                    if (listaId == null || txt != listaTxt || !Directory.Exists(Intercambio.Carpeta(listaId)))
                    {
                        listaId = Intercambio.NuevoId(); listaTxt = txt;
                        Directory.CreateDirectory(Intercambio.Carpeta(listaId));
                        File.WriteAllText(Path.Combine(Intercambio.Carpeta(listaId), "impresoras.txt"), txt, new UTF8Encoding(false));
                        Intercambio.Limpiar(listaId);
                    }
                    id = listaId; listaMs = Stopwatch.GetTimestamp() / (Stopwatch.Frequency / 1000);
                }
                ControlesCompartidos.Enviar("impresoras", id);
            }
            catch (Exception e) { Trace.WriteLine("imprimir: " + e.Message); }
        });
    }

    // "imprimir <id>": en un hilo propio; al terminar avisa "impreso <id>" o "imprerror <id>".
    static readonly HashSet<string> activos = new HashSet<string>();   // en cola o imprimiendo: un id repetido ya terminado se borra, uno activo no
    static readonly HashSet<string> vistos = new HashSet<string>(); static readonly Queue<string> ordenVistos = new Queue<string>();   // cada id se atiende una sola vez; se olvida el mas viejo, nunca todos
    // Impresoras con puerto PORTPROMPT: (Microsoft Print to PDF, XPS...) piden un archivo con un dialogo: sin pantalla retendrian el turno para siempre.
    static bool Interactiva(string n)
    {
        try { using (var k = Microsoft.Win32.Registry.LocalMachine.OpenSubKey(@"SYSTEM\CurrentControlSet\Control\Print\Printers\" + n)) return k != null && string.Equals(k.GetValue("Port") as string, "PORTPROMPT:", StringComparison.OrdinalIgnoreCase); }
        catch (Exception) { return true; }   // sin poder saberlo, no se ofrece
    }
    static int enCola; const int MaxCola = 4;   // trabajos esperando turno: mas = imprerror (el invitado no apila papel)
    static readonly object turno = new object();   // un trabajo a la vez: el spooler y la memoria de la rasterizacion no se multiplican
    public static void Atender(string id)
    {
        lock (vistos) { if (activos.Contains(id)) return; if (!vistos.Add(id)) { Intercambio.Borrar(Intercambio.Carpeta(id)); return; } activos.Add(id); ordenVistos.Enqueue(id); if (ordenVistos.Count > 2000) vistos.Remove(ordenVistos.Dequeue()); }
        if (Interlocked.Increment(ref enCola) > MaxCola) { Interlocked.Decrement(ref enCola); lock (vistos) activos.Remove(id); Intercambio.Borrar(Intercambio.Carpeta(id)); ControlesCompartidos.Enviar("imprerror", id); return; }   // rechazado: su PDF no se queda en disco
        ThreadPool.QueueUserWorkItem(_ =>
        {
            bool bien = false;
            lock (turno) try { bien = Imprimir(id, null); } catch (Exception e) { Trace.WriteLine("imprimir: " + e.Message); }
            Interlocked.Decrement(ref enCola); lock (vistos) activos.Remove(id);
            Intercambio.Borrar(Intercambio.Carpeta(id));   // el PDF (hasta 50 MB) no se queda; si sigue abierto, lo recoge Limpiar
            Intercambio.Limpiar(null);
            ControlesCompartidos.Enviar(bien ? "impreso" : "imprerror", id);
        });
    }

    internal static Dictionary<string, string> Opciones(string ruta)
    {
        var r = new Dictionary<string, string>();
        if (!Intercambio.Normal(ruta)) return null;
        byte[] b; int n = 0, k;   // una sola apertura y como mucho 1025 bytes: lo que se analiza es lo que se leyo
        using (var fs = File.OpenRead(ruta)) { b = new byte[1025]; while (n < b.Length && (k = fs.Read(b, n, b.Length - n)) > 0) n += k; }
        if (n > 1024) return null;
        foreach (var l in Encoding.UTF8.GetString(b, 0, n).Split('\n')) { int i = l.IndexOf('='); if (i > 0) r[l.Substring(0, i)] = l.Substring(i + 1).TrimEnd('\r'); }
        return r;
    }

    // salida != null solo en la autoprueba: imprime a ese archivo (Microsoft Print to PDF) sin dialogo.
    internal static bool Imprimir(string id, string salida)
    {
        if (!Intercambio.IdValido(id)) return false;
        var d = Intercambio.Carpeta(id); var pdf = Path.Combine(d, "trabajo.pdf");
        if (!Intercambio.Normal(pdf)) return false;
        var o = Opciones(Path.Combine(d, "trabajo.txt"));
        string nombre, vc; int copias;
        if (o == null || !o.TryGetValue("impresora", out nombre) || !o.TryGetValue("copias", out vc) || !int.TryParse(vc, out copias) || copias < 1 || copias > 99) return false;   // opciones ausentes o invalidas: ni predeterminada ni una copia
        bool existe = false; foreach (string n in System.Drawing.Printing.PrinterSettings.InstalledPrinters) if (n == nombre) existe = true;
        if (!existe || (salida == null && Interactiva(nombre))) return false;   // solo impresoras de Windows (nada de nombres arbitrarios ni rutas UNC) y sin dialogo
        // Una sola lectura acotada, a MEMORIA (hasta 50 MB): lo que se comprueba es lo que se imprime (el invitado puede cambiar el original) y no queda ningun PDF suelto en %TEMP% (PdfDocument no suelta un archivo hasta el GC).
        using (var ms = new Windows.Storage.Streams.InMemoryRandomAccessStream())
        {
            var s = ms.AsStreamForWrite(); long total = 0; int k;
            using (var fs = File.OpenRead(pdf))
            {
                var b = new byte[65536];
                while ((k = fs.Read(b, 0, b.Length)) > 0) { if ((total += k) > Intercambio.TopeArchivos) return false; s.Write(b, 0, k); }
            }
            s.Flush(); ms.Seek(0);
            var c = new byte[5]; var r = ms.AsStreamForRead(); if (r.Read(c, 0, 5) != 5 || Encoding.ASCII.GetString(c) != "%PDF-") return false;
            ms.Seek(0);
            return Rasterizar(ms, nombre, copias, o, salida);
        }
    }

    // Vencido el plazo se cancela y se espera a que la tarea WinRT termine de verdad: los streams (using de quien llama) no se sueltan con ella viva.
    // shortcut: si la cancelacion no se atiende, el turno de impresion queda esperando (seguro, no libera nada en uso); subir a un proceso aparte si importa
    static void Esperar(Windows.Foundation.IAsyncInfo op, System.Threading.Tasks.Task t)
    {
        if (t.Wait(PlazoPdfMs)) return;
        op.Cancel();
        try { t.Wait(); } catch (AggregateException a) when (a.InnerException is OperationCanceledException) { }   // otro fallo real sigue subiendo
        throw new TimeoutException("pdf");
    }

    static bool Rasterizar(Windows.Storage.Streams.IRandomAccessStream pdf, string nombre, int copias, Dictionary<string, string> o, string salida)
    {
        var carga = Windows.Data.Pdf.PdfDocument.LoadFromStreamAsync(pdf); var t2 = carga.AsTask();
        try { Esperar(carga, t2); } catch (TimeoutException) { return false; }
        var doc = t2.Result;
        if (doc.PageCount == 0 || doc.PageCount > MaxPaginas || (long)doc.PageCount * copias > 2 * MaxPaginas) return false;   // presupuesto: paginas x copias
        using (var pd = new System.Drawing.Printing.PrintDocument { DocumentName = "Surface Dual", PrintController = new System.Drawing.Printing.StandardPrintController() })   // StandardPrintController: sin dialogo de progreso en el escritorio
        {
        pd.PrinterSettings.PrinterName = nombre; pd.PrinterSettings.Copies = (short)copias;
        string v; if (o.TryGetValue("color", out v)) pd.DefaultPageSettings.Color = v == "1";
        if (pd.PrinterSettings.CanDuplex) pd.PrinterSettings.Duplex = o.TryGetValue("duplex", out v) && v == "1" ? System.Drawing.Printing.Duplex.Vertical : System.Drawing.Printing.Duplex.Simplex;   // una cara es explicito: el valor por omision depende de la impresora
        if (salida != null) { pd.PrinterSettings.PrintToFile = true; pd.PrinterSettings.PrintFileName = salida; }
        uint pagina = 0; Exception fallo = null;
        pd.PrintPage += (s, e) =>
        {
            try
            {
                // DestinationWidth <= 4000 px (A3 a 300 ppp): una pagina enorme no pide GB
                using (var p = doc.GetPage(pagina))
                using (var ms = new Windows.Storage.Streams.InMemoryRandomAccessStream())
                {
                    double w = p.Size.Width / 96 * Ppp, h = p.Size.Height / 96 * Ppp, esc = Math.Min(1.0, Math.Min(4000 / Math.Max(w, 1), 6000 / Math.Max(h, 1)));   // ancho Y alto acotados: una pagina enorme no pide GB
                    var render = p.RenderToStreamAsync(ms, new Windows.Data.Pdf.PdfPageRenderOptions { DestinationWidth = (uint)Math.Max(1, w * esc), DestinationHeight = (uint)Math.Max(1, h * esc) });
                    Esperar(render, render.AsTask());
                    using (var img = System.Drawing.Image.FromStream(ms.AsStream()))
                    {
                        // el origen de .NET es el area imprimible: se corrige el margen fisico; la pagina entera cabe con su proporcion
                        var g = e.Graphics; var pb = e.PageBounds;
                        g.TranslateTransform(-e.PageSettings.HardMarginX, -e.PageSettings.HardMarginY);
                        float k = Math.Min((float)pb.Width / img.Width, (float)pb.Height / img.Height);
                        g.DrawImage(img, (pb.Width - img.Width * k) / 2, (pb.Height - img.Height * k) / 2, img.Width * k, img.Height * k);
                    }
                }
                pagina++; e.HasMorePages = pagina < doc.PageCount;
            }
            catch (Exception x) { fallo = x; e.Cancel = true; e.HasMorePages = false; }
        };
        pd.Print();
        if (fallo != null) throw fallo;
        return true;
        }
    }

    public static int Autoprueba()
    {
        var viejo = Intercambio.Dir; Intercambio.Dir = Path.Combine(Path.GetTempPath(), "sd_impr_" + Intercambio.NuevoId());
        try
        {
            var id = Intercambio.NuevoId(); var d = Intercambio.Carpeta(id); Directory.CreateDirectory(d);
            // PDF minimo de una pagina A4 con una linea de texto (xref a mano: lo bastante para Windows.Data.Pdf)
            var cuerpo = new[] { "<< /Type /Catalog /Pages 2 0 R >>", "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >>",
                "<< /Length 44 >>\nstream\nBT /F1 24 Tf 72 720 Td (Surface Dual) Tj ET\nendstream", "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>" };
            var sb = new StringBuilder("%PDF-1.4\n"); var pos = new int[6];
            for (int i = 0; i < 5; i++) { pos[i + 1] = sb.Length; sb.Append(i + 1).Append(" 0 obj\n").Append(cuerpo[i]).Append("\nendobj\n"); }
            int xr = sb.Length; sb.Append("xref\n0 6\n0000000000 65535 f \n");
            for (int i = 1; i <= 5; i++) sb.Append(pos[i].ToString("D10")).Append(" 00000 n \n");
            sb.Append("trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n").Append(xr).Append("\n%%EOF\n");
            File.WriteAllBytes(Path.Combine(d, "trabajo.pdf"), Encoding.ASCII.GetBytes(sb.ToString()));
            File.WriteAllText(Path.Combine(d, "trabajo.txt"), "impresora=Microsoft Print to PDF\ncopias=1\ncolor=1\n");
            var sal = Path.Combine(Intercambio.Dir, "salida.pdf");
            if (!Imprimir(id, sal)) { Console.WriteLine("imprimir: FALLO (no imprimio)"); return 1; }
            if (!File.Exists(sal) || new FileInfo(sal).Length < 1000) { Console.WriteLine("imprimir: FALLO (sin salida)"); return 1; }
            // rechazos: impresora inventada, id mal formado, PDF falso
            File.WriteAllText(Path.Combine(d, "trabajo.txt"), "impresora=\\\\servidor\\x\ncopias=1\n");
            if (Imprimir(id, sal) || Imprimir("../x", sal)) { Console.WriteLine("imprimir: FALLO (acepto lo invalido)"); return 1; }
            id = Intercambio.NuevoId(); d = Intercambio.Carpeta(id); Directory.CreateDirectory(d);   // el PDF anterior sigue abierto hasta el GC
            File.WriteAllText(Path.Combine(d, "trabajo.pdf"), "no soy pdf"); File.WriteAllText(Path.Combine(d, "trabajo.txt"), "impresora=Microsoft Print to PDF\ncopias=1\n");   // opciones validas: solo el PDF es lo falso
            if (Imprimir(id, sal)) { Console.WriteLine("imprimir: FALLO (PDF falso)"); return 1; }
            Console.WriteLine("imprimir: OK"); return 0;
        }
        finally { try { Directory.Delete(Intercambio.Dir, true); } catch (Exception) { } Intercambio.Dir = viejo; }
    }
}

// Portapapeles compartido (punto 7): texto, imagen y archivos, por el canal del agente (imagen/archivos: ver Intercambio). Texto: "clip <base64 UTF-8>" (tope Tope). Sin sondeo:
// WM_CLIPBOARDUPDATE. Sin ecos: lo que llega de Android queda como último "clip" y ControlesCompartidos no lo reenvía.
class PortapapelesCompartido : NativeWindow
{
    [DllImport("user32.dll")] static extern bool AddClipboardFormatListener(IntPtr h);
    public const int Tope = 256 * 1024;   // en base64 (~192 KB de texto): más grande no se comparte
    [DllImport("user32.dll")] static extern uint GetClipboardSequenceNumber();
    static PortapapelesCompartido yo;
    static int hasta; static uint ultimaSec; static string ultimoClave, ultimoId;   // hasta: TickCount hasta el que se ignora el eco de lo que acabamos de poner; ultimaSec: imagen/archivos ya enviados
    readonly SynchronizationContext ui = SynchronizationContext.Current;

    public PortapapelesCompartido()
    {
        CreateHandle(new CreateParams());
        AddClipboardFormatListener(Handle);
        yo = this;
    }

    protected override void WndProc(ref Message m)
    {
        base.WndProc(ref m);
        if (m.Msg == 0x031D) Leer();
    }

    void Leer()
    {
        if (!Enlace.Activo) return;   // con Windows delante no se lee nada: al mostrar Android se publica el actual
        if (unchecked(Environment.TickCount - hasta) < 0) return;   // eco de lo que acabamos de poner
        string t;
        try
        {
            uint sec = GetClipboardSequenceNumber();
            if (sec == ultimaSec) { if (ultimoId != null) ControlesCompartidos.Enviar(ultimoClave, ultimoId); return; }   // al mostrar Android: el mismo id, sin copiar otra vez
            if (Clipboard.ContainsFileDropList())
            {
                ultimaSec = sec; var lista = Clipboard.GetFileDropList();   // la lista se captura aqui; la copia (hasta 50 MB, OneDrive) va fuera del hilo de la ventana
                ThreadPool.QueueUserWorkItem(_ => Compartir("clipfiles", Intercambio.GuardarArchivos(lista)));
                return;
            }
            t = Clipboard.ContainsText() ? Clipboard.GetText() : null;
            if (string.IsNullOrEmpty(t) && Clipboard.ContainsImage())   // texto primero: Excel y navegadores ponen texto E imagen
            {
                ultimaSec = sec;
                var img = Clipboard.GetImage();   // se captura aqui; el PNG se codifica fuera del hilo de la ventana
                ThreadPool.QueueUserWorkItem(_ => { using (img) Compartir("clipimg", img == null ? null : Intercambio.GuardarImagen(img)); });
                return;
            }
        }
        catch (ExternalException) { return; }
        if (string.IsNullOrEmpty(t)) return;   // vacío: Android conserva el suyo
        string b = Convert.ToBase64String(Encoding.UTF8.GetBytes(t));
        if (b.Length <= Tope) ControlesCompartidos.Enviar("clip", b); else Trace.WriteLine("clip: demasiado grande");
    }

    static void Compartir(string clave, string id)
    {
        ultimoClave = clave; ultimoId = id;
        if (id == null) return;
        Intercambio.Limpiar(id);
        ControlesCompartidos.Olvidar("clip");   // un solo estado: el mismo texto copiado despues de la imagen debe volver a enviarse
        ControlesCompartidos.Enviar(clave, id);
    }

    public static void Publicar() { var y = yo; if (y != null) y.ui.Post(x => y.Leer(), null); }

    public static void PonerCopia(string id, bool imagen)   // lo de Android ya esta en Intercambio\<id>
    {
        var y = yo;
        ThreadPool.QueueUserWorkItem(_ => Intercambio.Limpiar(id));   // sin esto, lo que llega de Android solo se limpiaria cuando Windows comparta algo
        if (y != null) y.ui.Post(x =>
        {
            try
            {
                if (imagen) { using (var i = Intercambio.LeerImagen(id)) { if (i == null) return; hasta = Environment.TickCount + 700; Clipboard.SetImage(i); } }
                else { var l = Intercambio.LeerArchivos(id); if (l == null) return; hasta = Environment.TickCount + 700; Clipboard.SetFileDropList(l); }
                ultimaSec = GetClipboardSequenceNumber(); ultimoId = null;   // lo de Android no se reenvia a Android
                ControlesCompartidos.Olvidar("clip");
            }
            catch (Exception e) { Trace.WriteLine("clip: " + e.Message); }
        }, null);
    }

    public static void Poner(string t)
    {
        var y = yo;
        if (y != null) y.ui.Post(x => { try { if (t.Length > 0) Clipboard.SetText(t); else Clipboard.Clear(); } catch (Exception e) { Trace.WriteLine("clip: " + e.Message); } }, null);
    }
}

// Giro (punto 12): la orientación física que da Windows gira Android ("rot 0|90|180|270", grados en sentido antihorario,
// igual que Surface.ROTATION_* de Android). Con Android delante Windows no gira su pantalla: el panel queda apaisado
// (2880x1920) y Android gira su contenido. Sin sondeo: aviso del sensor. Respeta el bloqueo de giro de Windows.
static class GiroCompartido
{
    [DllImport("user32.dll")] static extern bool SetDisplayAutoRotationPreferences(int o);
    [DllImport("user32.dll")] static extern bool GetAutoRotationState(out int estado);
    // E22 (18/11): la preferencia solo rige con el Visor en primer plano (y Microsoft no la garantiza): si otra ventana tiene
    // el foco, Windows gira su escritorio y se ve antes que Android. Con Android a la vista se echa el "Bloqueo de giro" de
    // Windows y se quita al salir. shortcut: SetAutoRotation sin documentar (user32 ordinal 2507, el del interruptor de
    // Ajustes rápidos); si una versión de Windows lo quita, falla y queda solo la preferencia.
    [DllImport("user32.dll", EntryPoint = "#2507")] static extern bool SetAutoRotation(bool activar);
    const string Clave = @"HKEY_CURRENT_USER\Software\SurfaceDual";
    static bool mostrado; static int intentosGiro; static System.Windows.Forms.Timer reintentoGiro;
    static bool bloqueoUsuario;   // el bloqueo que ya tenía el usuario: Android tampoco gira (como antes)
    static Windows.Devices.Sensors.SimpleOrientationSensor sensor;

    public static void Iniciar()
    {
        Soltar();   // si el Visor murió con el bloqueo echado
        Application.ApplicationExit += (s, e) => Soltar();
        try { sensor = Windows.Devices.Sensors.SimpleOrientationSensor.GetDefault(); }
        catch (Exception e) { Trace.WriteLine("giro: " + e.Message); }
    }

    static bool Nuestro() { try { return (Microsoft.Win32.Registry.GetValue(Clave, "GiroBloqueado", 0) as int?) == 1; } catch (Exception) { return false; } }
    static bool Bloqueado() { int e; return GetAutoRotationState(out e) && (e & 1 /* AR_DISABLED */) != 0; }
    internal static void Soltar()
    {
        if (!Nuestro()) return;
        try { if (SetAutoRotation(true)) Microsoft.Win32.Registry.SetValue(Clave, "GiroBloqueado", 0); }   // si falla, se reintenta al salir o al arrancar
        catch (Exception e) { Trace.WriteLine("giro: " + e.Message); }
    }

    // En el hilo de la ventana. El aviso del sensor solo con Android delante (con Windows delante nadie lo necesita).
    public static void Mostrado(bool si)
    {
        mostrado = si; intentosGiro = 0;
        SetDisplayAutoRotationPreferences(si ? 1 /* LANDSCAPE */ : 0 /* NONE */);
        if (si) Bloquear(); else Soltar();
        if (sensor == null) return;
        sensor.OrientationChanged -= Cambio;   // nunca dos veces
        if (si) sensor.OrientationChanged += Cambio;
    }

    static void Bloquear()
    {
        if (Nuestro()) return;   // ya echado (Mostrado se repite): bloqueoUsuario sigue siendo el de antes
        try
        {
            bloqueoUsuario = Bloqueado();
            // Solo con Windows ya apaisado: el bloqueo congela la orientación actual (en vertical, Android saldría en una
            // franja). shortcut: monitor principal = panel de la Surface; con pantalla externa como principal, revisar.
            if (bloqueoUsuario) return;
            if (SystemInformation.PrimaryMonitorSize.Width <= SystemInformation.PrimaryMonitorSize.Height)
            {   // Windows estaba vertical al abrir: la preferencia lo pone apaisado en un instante; se reintenta (6 x 0,7 s) en vez de dejar a Android en una franja
                if (++intentosGiro <= 6) { if (reintentoGiro == null) { reintentoGiro = new System.Windows.Forms.Timer { Interval = 700 }; reintentoGiro.Tick += (s, e) => { reintentoGiro.Stop(); if (mostrado) Bloquear(); }; } reintentoGiro.Start(); }
                return;
            }
            intentosGiro = 0;
            Microsoft.Win32.Registry.SetValue(Clave, "GiroBloqueado", 1);   // antes de bloquear: si el proceso muere, el próximo arranque lo suelta
            if (!SetAutoRotation(false)) Microsoft.Win32.Registry.SetValue(Clave, "GiroBloqueado", 0);   // falló: queda solo la preferencia
        }
        catch (Exception e) { Trace.WriteLine("giro: " + e.Message); }
    }

    static void Cambio(Windows.Devices.Sensors.SimpleOrientationSensor s, Windows.Devices.Sensors.SimpleOrientationSensorOrientationChangedEventArgs e) { Enviar(e.Orientation); }

    public static void Publicar() { var s = sensor; if (s != null) Enviar(s.GetCurrentOrientation()); }

    static void Enviar(Windows.Devices.Sensors.SimpleOrientation o)
    {
        if ((int)o > 3 || bloqueoUsuario) return;   // boca arriba/abajo: el último. El bloqueo propio (Mostrado) no cuenta
        ControlesCompartidos.Enviar("rot", ((int)o * 90).ToString());
    }
}

// Batería de Windows en la de Android ("bat <porcentaje>,<red on|off>,<estado>" por el canal del agente). Sin sondeo:
// WM_POWERBROADCAST con el aviso de porcentaje (GUID_BATTERY_PERCENTAGE_REMAINING).
class BateriaCompartida : NativeWindow
{
    [DllImport("user32.dll")] static extern IntPtr RegisterPowerSettingNotification(IntPtr h, ref Guid g, int flags);
    static Guid porcentaje = new Guid("A7AD8041-B45A-4CAE-87A3-EECBB468A9E1");

    public BateriaCompartida()
    {
        CreateHandle(new CreateParams());
        RegisterPowerSettingNotification(Handle, ref porcentaje, 0);
    }

    protected override void WndProc(ref Message m)
    {
        base.WndProc(ref m);
        if (m.Msg == 0x0218) ControlesCompartidos.Enviar("bat", Estado());   // solo encola; sin cambios no se manda (sin ecos)
    }

    public static string Estado()
    {
        var p = SystemInformation.PowerStatus;
        int pct = p.BatteryLifePercent > 1 ? 100 : (int)Math.Round(p.BatteryLifePercent * 100);
        bool red = p.PowerLineStatus == PowerLineStatus.Online;
        string e = (p.BatteryChargeStatus & BatteryChargeStatus.Charging) != 0 ? "charging"
                 : red ? (pct >= 100 ? "full" : "not-charging") : "discharging";
        return pct + "," + (red ? "on" : "off") + "," + e;
    }
}

static class ControlesCompartidos
{
    public static bool simularWifi;
    static TcpClient cliente;
    static readonly Dictionary<string, string> ultimo = new Dictionary<string, string>();
    static readonly System.Collections.Specialized.OrderedDictionary pendientes = new System.Collections.Specialized.OrderedDictionary();
    static readonly AutoResetEvent hayPendientes = new AutoResetEvent(false);
    static readonly object cerrojo = new object();
    static Guid propio = Guid.NewGuid();
    static int briLocal = Environment.TickCount - 100000;
    static IMMDeviceEnumerator enumerador;
    static IAudioEndpointVolume vol;
    static readonly AvisoVolumen avisoVol = new AvisoVolumen();
    static readonly AvisoDispositivo avisoDisp = new AvisoDispositivo();
    static ManagementEventWatcher brillo; static bool brilloQuiere = true; static readonly object cerrojoBrillo = new object();
    // Con Android oculto (VM en pausa) nadie usa el brillo: el watcher WMI no despierta el Visor; vuelve con Mostrado(true).
    public static void Brillo(bool si)
    {
        lock (cerrojoBrillo) brilloQuiere = si;   // el deseado se guarda ya; el trabajador aplica siempre el último, aunque lleguen desordenados
        ThreadPool.QueueUserWorkItem(_ => { lock (cerrojoBrillo) { try { if (brillo != null) { if (brilloQuiere) brillo.Start(); else brillo.Stop(); } } catch (Exception e) { Trace.WriteLine("brillo: " + e.Message); } } });
    }
    static IReadOnlyList<Radio> radios = new Radio[0];
    static System.Threading.Tasks.Task radioPendiente;
    static readonly object radioCerrojo = new object();

    public static void Iniciar(Func<string> obtenerIp)
    {
        new Thread(() =>
        {
            try { enumerador = (IMMDeviceEnumerator)new MMDeviceEnumerator(); enumerador.RegisterEndpointNotificationCallback(avisoDisp); Altavoz(); }
            catch (Exception e) { Trace.WriteLine("volumen: " + e.Message); }
            try
            {
                brillo = new ManagementEventWatcher(@"root\wmi", "SELECT * FROM WmiMonitorBrightnessEvent");
                brillo.EventArrived += (s, e) => { if (Environment.TickCount - briLocal > 1000) Enviar("bri", Convert.ToString(e.NewEvent["Brightness"])); };
                lock (cerrojoBrillo) { if (brilloQuiere) brillo.Start(); }
            }
            catch (Exception e) { Trace.WriteLine("brillo: " + e.Message); }
            try
            {
                if (Radio.RequestAccessAsync().AsTask().Result == RadioAccessStatus.Allowed) radios = Radio.GetRadiosAsync().AsTask().Result;
                foreach (var r in radios) r.StateChanged += (x, o) => EnviarRadio(x);
            }
            catch (Exception e) { Trace.WriteLine("radios: " + e.Message); }
            new Thread(Escritor) { IsBackground = true }.Start();
            // Ahorro de energía de Windows -> Android (pedido del usuario 16/11: compartido). Sin sondeo: aviso de WinRT.
            try { Windows.System.Power.PowerManager.EnergySaverStatusChanged += (s, e) => EnviarAhorro(); }
            catch (Exception e) { Trace.WriteLine("ahorro: " + e.Message); }
            Microsoft.Win32.SystemEvents.TimeChanged += (s, e) => EnviarRegion();
            Microsoft.Win32.SystemEvents.UserPreferenceChanged += (s, e) => { if (e.Category == Microsoft.Win32.UserPreferenceCategory.Locale) EnviarRegion(); };

            var desdeEncender = Stopwatch.StartNew();   // el primer minuto tras encender se reintenta cada 1 s (el agente de Android aún no escucha)
            while (true)
            {
                try
                {
                    string ip = obtenerIp != null ? obtenerIp() : null;
                    if (!string.IsNullOrEmpty(ip))
                    {
                        var c = new TcpClient();
                        try { if (!c.ConnectAsync(ip, 4449).Wait(1000)) throw new TimeoutException(); }   // un SYN sin respuesta colgaba ~21 s
                        catch { c.Close(); if (ip == VisorVM.ipBuena) VisorVM.ipBuena = null; throw; }   // también si se rechaza antes de 1 s (AggregateException): sin fuga por reintento
                        VisorVM.ipBuena = ip;   // la buena entre varias IP con la MAC de la VM (F7/plan/ip_vm_duplicada.md)
                        c.SendTimeout = 500; c.NoDelay = true;   // la rueda va en líneas cortas: Nagle la daría a tirones
                        lock (cerrojo) { if (cliente != null) cliente.Close(); cliente = c; ultimo.Clear(); pendientes.Clear(); }
                        Republicar();
                        Leer(c);
                        if (Lectura) { Lectura = false; var a = AlLectura; if (a != null) a(); }   // sin sesión, el modo lectura no sigue en Windows
                        Escritorio = false;   // sin agente, las teclas de siempre; al reconectar lo repite
                        Ubicacion(false);   // sin sesión no hay quien pida la ubicación: el agente lo repite al reconectar
                        RestaurarAhorro();
                    }
                }
                catch (Exception e) { Trace.WriteLine("enlace: " + e.Message); }
                VisorVM.Reintentar(desdeEncender.ElapsedMilliseconds < 60000 ? 1000 : 5000);   // con la VM en pausa, ni WMI ni conexión hasta reanudar
            }
        }) { IsBackground = true }.Start();
    }

    static void Leer(TcpClient c)
    {
        try
        {
            var s = new BufferedStream(c.GetStream());   // líneas "clip" largas: sin una llamada al sistema por byte
            var l = new StringBuilder();
            for (int b; (b = s.ReadByte()) >= 0; )
                if (b == '\n') { Aplicar(l.ToString()); l.Clear(); }
                else if (l.Length >= 64 && (l.Length >= PortapapelesCompartido.Tope + 5 || l.Length == 64 && l.ToString(0, 5) != "clip ")) break;   // solo "clip" pasa de 64
                else l.Append((char)b);
        }
        catch (Exception) { }
        lock (cerrojo) if (cliente == c) cliente = null;
        c.Close();
    }

    internal static volatile int[] Asa;   // { lado (1 = derecha), y0, y1 } en píxeles de Android; null = sin asa
    internal static Action<string> DelLauncher;
    internal static volatile bool Lectura;   // modo lectura de Android ("lectura on|off" del agente): el visor baja a 60 Hz y amplía EcoQoS
    internal static Action AlLectura;
    internal static volatile bool Escritorio;   // modo escritorio de Android ("escritorio 1|0" del agente, lo observado): rutas de teclas de TeclasVisor
    internal static volatile int Giro;     // rotación de Android (0-3, del agente): el visor gira con ella sus zonas de gestos
    internal static Action Reposo;         // Windows bloqueado y Android sin sonar: el visor pausa la VM   // el visor: "windows" / "apagar" que el launcher manda por el agente
    internal static volatile int[] Isla;  // { x0, y0, x1, y1 } de la isla compacta en píxeles de Android; null = no se ve
    static bool Aplicar(string l)
    {
        Trace.WriteLine("<- " + Resumen(l));
        var p = l.Split(' ');
        int n;
        if (p.Length != 2) return false;
        // Asa del Panel Edge del launcher: "asa d,1200,1500" (lado d/i, franja vertical en píxeles de Android) u "asa off".
        // El visor no convierte en "Atrás" los toques que empiezan en ella (punto 19, 17/11).
        if (p[0] == "giro" && p[1].Length == 1 && p[1][0] >= '0' && p[1][0] <= '3') { Giro = p[1][0] - '0'; return true; }
        if (p[0] == "escritorio" && (p[1] == "1" || p[1] == "0")) {   // lo observado; el agente vive en esta conexión: suelta el pedido ya escrito por ella
            Escritorio = p[1] == "1";
            lock (cerrojo) if (p[1] == escritorioPedido && escritorioEscrito == escritorioGen && escritorioPor != null && escritorioPor == cliente) escritorioPedido = null;   // solo la respuesta a lo pedido (una vieja del estado contrario no lo suelta)
            return true; }
        if (p[0] == "reposo" && p[1] == "1") { var r = Reposo; if (r != null) r(); return true; }
        if (p[0] == "volver" && (p[1] == "windows" || p[1] == "apagar"))
        {
            var d = DelLauncher;
            if (d != null) d(p[1]);
            return true;
        }
        if (p[0] == "asa")
        {
            var a = p[1].Split(',');
            int y0, y1;
            if (p[1] == "off") Asa = null;
            else if (a.Length == 3 && (a[0] == "d" || a[0] == "i") && int.TryParse(a[1], out y0) && int.TryParse(a[2], out y1) && y0 >= 0 && y1 > y0 && y1 - y0 <= 4000)
                Asa = new int[] { a[0] == "d" ? 1 : 0, y0, y1 };
            return true;
        }
        // Isla dinámica del launcher (va bajo la barra de estado de Android, que no la deja tocar): "isla x0,y0,x1,y1" en
        // píxeles de Android u "isla off". Los toques que empiezan dentro los convierte el visor en gestos de la isla.
        if (p[0] == "isla")
        {
            var a = p[1].Split(',');
            int x0, y0, x1, y1;
            if (p[1] == "off") Isla = null;
            else if (a.Length == 4 && int.TryParse(a[0], out x0) && int.TryParse(a[1], out y0) && int.TryParse(a[2], out x1) && int.TryParse(a[3], out y1)
                     && x0 >= 0 && y0 >= 0 && x1 > x0 && y1 > y0 && x1 - x0 <= 2000 && y1 - y0 <= 400)
                Isla = new int[] { x0, y0, x1, y1 };
            return true;
        }
        bool numero = int.TryParse(p[1], out n) && n >= 0 && n <= 100 && p[1] == n.ToString();
        bool onOff = p[1] == "on" || p[1] == "off";
        if (!(p[0] == "vol" || p[0] == "bri" ? numero
            : p[0] == "wifi" || p[0] == "bt" || p[0] == "ahorro" || p[0] == "gps" || p[0] == "lectura" ? onOff
            : p[0] == "clip" ? p[1].Length > 0 && p[1].Length <= PortapapelesCompartido.Tope && Enlace.Activo   // clip: solo con Android delante
            : p[0] == "imprimir" ? Intercambio.IdValido(p[1])   // imprimir sigue aunque el usuario ya haya vuelto a Windows: si no, el PDF se queda y Android espera 10 min
            : (p[0] == "clipimg" || p[0] == "clipfiles") && Intercambio.IdValido(p[1]) && Enlace.Activo)) return false;
        lock (cerrojo) { ultimo[p[0]] = p[1]; pendientes.Remove(p[0]); }
        bool radioAplicado = false;
        try
        {
            if (p[0] == "clip") PortapapelesCompartido.Poner(Encoding.UTF8.GetString(Convert.FromBase64String(p[1])));
            else if (p[0] == "clipimg" || p[0] == "clipfiles") PortapapelesCompartido.PonerCopia(p[1], p[0] == "clipimg");
            else if (p[0] == "imprimir") Impresion.Atender(p[1]);
            else if (p[0] == "gps") Ubicacion(p[1] == "on");
            else if (p[0] == "ahorro") Ahorro(p[1] == "on");
            else if (p[0] == "lectura") { Lectura = p[1] == "on"; var a = AlLectura; if (a != null) a(); }
            else if (p[0] == "vol")
            {
                if (vol != null) vol.SetMasterVolumeLevelScalar(n / 100f, ref propio);
                if (vol != null && n > 0) vol.SetMute(false, ref propio);
            }
            else if (p[0] == "bri")
            {
                briLocal = Environment.TickCount;
                using (var b = new ManagementObjectSearcher(@"root\wmi", "SELECT * FROM WmiMonitorBrightnessMethods"))
                    foreach (ManagementObject o in b.Get()) o.InvokeMethod("WmiSetBrightness", new object[] { 0u, (byte)n });
            }
            else if (p[0] == "wifi" || p[0] == "bt")
            {
                bool encender = p[1] == "on";
                lock (radioCerrojo) foreach (var r in radios)
                {
                    if (r.Kind != (p[0] == "wifi" ? RadioKind.WiFi : RadioKind.Bluetooth) || (r.State == RadioState.On) == encender) continue;
                    if (simularWifi && r.Kind == RadioKind.WiFi) { Trace.WriteLine("simulado: " + r.Kind + " " + p[1]); continue; }
                    if (radioPendiente != null && !radioPendiente.Wait(4000)) { Trace.WriteLine("radio ocupado"); continue; }
                    var t = r.SetStateAsync(encender ? RadioState.On : RadioState.Off).AsTask();
                    radioPendiente = t;
                    radioAplicado = t.Wait(4000) && t.Result == RadioAccessStatus.Allowed;
                    if (!radioAplicado) Trace.WriteLine("radio " + r.Kind + ": " + (t.IsCompleted ? t.Result.ToString() : "sin respuesta en 4 s"));
                }
            }
        }
        catch (Exception e) { Trace.WriteLine("aplicar: " + e.Message); }
        if (p[0] == "vol") EnviarVolActual();
        else if (p[0] == "bri") EnviarBrillo();
        else if ((p[0] == "wifi" || p[0] == "bt") && !radioAplicado) foreach (var r in radios) EnviarRadio(r);
        return radioAplicado;
    }

    // Ubicación (punto 12): Windows -> "loc lat,lon,precisión" solo mientras una app de Android pide el GPS ("gps on" del
    // agente) y Android está delante; si no, el Geolocator se suelta (deja de gastar). pedido null: solo recalcular.
    static Windows.Devices.Geolocation.Geolocator geo;
    static bool gpsPedido;
    static readonly object gpsCerrojo = new object();
    internal static void Ubicacion(bool? pedido)
    {
        lock (gpsCerrojo)
        {
            if (pedido.HasValue) gpsPedido = pedido.Value;
            bool querer = gpsPedido && Enlace.Activo;
            if (querer == (geo != null)) return;
            try
            {
                if (querer)
                {
                    geo = new Windows.Devices.Geolocation.Geolocator { ReportInterval = 30000, MovementThreshold = 10 };
                    geo.PositionChanged += Posicion;
                }
                else { geo.PositionChanged -= Posicion; geo = null; }
            }
            catch (Exception e) { Trace.WriteLine("ubicación: " + e.Message); geo = null; }
        }
    }

    static void Posicion(Windows.Devices.Geolocation.Geolocator g, Windows.Devices.Geolocation.PositionChangedEventArgs e)
    {
        var c = e.Position.Coordinate; var p = c.Point.Position;
        Enviar("loc", string.Format(System.Globalization.CultureInfo.InvariantCulture, "{0:F6},{1:F6},{2:F0}", p.Latitude, p.Longitude, Math.Min(c.Accuracy, 999999)));
    }

    // Ahorro de batería de Android -> ahorro de energía de Windows (punto 8). Sin administrador ni API oculta: el umbral
    // "activar al X %" del plan activo pasa a 100 % y al quitarlo vuelve al del usuario (guardado en el registro, por si
    // el Visor muere). La WNF_PO_ENERGY_SAVER_OVERRIDE se descartó: sin documentar ni fuente del identificador.
    // shortcut: con cargador o al 100 % Windows no lo enciende (medido 17/11 en CA: Disabled -> Off); no hay API documentada para forzarlo.
    [DllImport("powrprof.dll")] static extern uint PowerGetActiveScheme(IntPtr raiz, out IntPtr plan);
    [DllImport("powrprof.dll")] static extern uint PowerReadDCValueIndex(IntPtr raiz, ref Guid plan, ref Guid grupo, ref Guid ajuste, out uint valor);
    [DllImport("powrprof.dll")] static extern uint PowerWriteDCValueIndex(IntPtr raiz, ref Guid plan, ref Guid grupo, ref Guid ajuste, uint valor);
    [DllImport("powrprof.dll")] static extern uint PowerSetActiveScheme(IntPtr raiz, ref Guid plan);
    [DllImport("kernel32.dll")] static extern IntPtr LocalFree(IntPtr p);
    static Guid subAhorro = new Guid("de830923-a562-41af-a086-e3a2c6bad2da"), umbral = new Guid("e69653ca-cf7f-4f05-aa73-cb833fa90ad4");
    static readonly object ahorroCerrojo = new object();
    const string Clave = @"Software\SurfaceDual";

    static bool PlanActivo(out Guid plan)
    {
        IntPtr pp; plan = Guid.Empty;
        if (PowerGetActiveScheme(IntPtr.Zero, out pp) != 0) return false;
        plan = (Guid)Marshal.PtrToStructure(pp, typeof(Guid)); LocalFree(pp);
        return true;
    }

    static void Ahorro(bool on)
    {
        if (!on) { RestaurarAhorro(); return; }
        lock (ahorroCerrojo)
        {
            Guid plan; uint v;
            if (!PlanActivo(out plan)) return;
            using (var k = Microsoft.Win32.Registry.CurrentUser.CreateSubKey(Clave))
                if (k.GetValue("UmbralAhorroPlan") as string != plan.ToString())
                {
                    RestaurarAhorro();   // otro plan activo desde entonces: el viejo vuelve a su valor primero
                    if (PowerReadDCValueIndex(IntPtr.Zero, ref plan, ref subAhorro, ref umbral, out v) != 0) return;   // sin el original no se toca
                    k.SetValue("UmbralAhorroOriginal", (int)v); k.SetValue("UmbralAhorroPlan", plan.ToString());
                }
            if (PowerWriteDCValueIndex(IntPtr.Zero, ref plan, ref subAhorro, ref umbral, 100) == 0) PowerSetActiveScheme(IntPtr.Zero, ref plan);
        }
    }

    // Plan y valor guardados en HKCU: al ocultar Android, al perder la sesión, al cerrar el Visor y al arrancar (si murió).
    internal static void RestaurarAhorro()
    {
        lock (ahorroCerrojo)
            using (var k = Microsoft.Win32.Registry.CurrentUser.OpenSubKey(Clave, true))
            {
                var s = k == null ? null : k.GetValue("UmbralAhorroPlan") as string;
                var v = k == null ? null : k.GetValue("UmbralAhorroOriginal") as int?;
                Guid plan, activo;
                if (s == null || v == null || !Guid.TryParse(s, out plan)) return;
                if (PowerWriteDCValueIndex(IntPtr.Zero, ref plan, ref subAhorro, ref umbral, (uint)v.Value) != 0) return;   // queda guardado: se reintenta
                k.DeleteValue("UmbralAhorroPlan", false); k.DeleteValue("UmbralAhorroOriginal", false);
                if (PlanActivo(out activo) && activo == plan) PowerSetActiveScheme(IntPtr.Zero, ref plan);
            }
    }

    static string Resumen(string l)   // en el registro, ni el portapapeles ni la ubicación: solo clave y tamaño
    {
        return l.StartsWith("clip ") || l.StartsWith("loc ") ? l.Substring(0, l.IndexOf(' ')) + " (" + l.Length + " c)" : l;
    }

    public static string Bluetooth(string orden)
    {
        if ((orden == "bt on" || orden == "bt off") && Aplicar(orden)) return orden.Substring(3);
        foreach (var r in radios) if (r.Kind == RadioKind.Bluetooth) return r.State == RadioState.On ? "on" : "off";
        return "no";
    }

    public static void Republicar()
    {
        EnviarVolActual(); EnviarBrillo();
        foreach (var r in radios) EnviarRadio(r);
        EnviarRegion(); EnviarAhorro(); Enviar("bat", BateriaCompartida.Estado());
        GiroCompartido.Publicar(); PortapapelesCompartido.Publicar(); ContinuarAqui.Publicar(); Impresion.Publicar();   // el portapapeles llega después de "listo" (hilo de la ventana)
        lock (cerrojo) if (escritorioPedido != null) pendientes["escritorio"] = escritorioPedido;   // el agente lo aplica y lo anuncia tras "listo"
        Enviar("listo", "1");
        hayPendientes.Set();
    }

    internal static void Olvidar(string clave) { lock (cerrojo) ultimo.Remove(clave); }

    internal static bool Enviar(string clave, string valor)   // false = sin agente conectado
    {
        lock (cerrojo)
        {
            string u;
            if (cliente == null) return false;
            if (clave != "flotar" && clave != "split" && clave != "panel" && clave != "isla" && clave != "despierta" && clave != "selector" && clave != "pellizco" && clave != "ventana" && ultimo.TryGetValue(clave, out u) && u == valor) { pendientes.Remove(clave); return true; }
            pendientes[clave] = clave == "selector" ? SumarSelector((string)pendientes[clave], valor) : clave == "ventana" ? SumarVentana((string)pendientes[clave], valor) : valor;
        }
        hayPendientes.Set();
        return true;
    }
    // Selector del trackpad: la última orden pendiente gana, salvo un "soltar"/"cancelar" aún sin enviar, que se queda delante (el agente separa por ';').
    internal static string SumarSelector(string pendiente, string valor)
    {
        if (pendiente == null) return valor;
        int i = Math.Max(pendiente.LastIndexOf("soltar", StringComparison.Ordinal), pendiente.LastIndexOf("cancelar", StringComparison.Ordinal));
        if (i < 0) return valor;
        int fin = pendiente.IndexOf(';', i);
        return (fin < 0 ? pendiente.Substring(i) : pendiente.Substring(i, fin - i)) + ";" + valor;   // solo el último final: la línea no crece
    }

    // Órdenes de ventana (modo escritorio): en orden, hasta 4 sin enviar (el agente separa por ';'). shortcut: con 4 sin enviar (enlace atascado) la nueva se descarta.
    internal static string SumarVentana(string pendiente, string valor) { return pendiente == null ? valor : pendiente.Split(';').Length >= 4 ? pendiente : pendiente + ";" + valor; }

    // Ratón real (F7/plan/escritorio_112_tandaFG.md): "raton a;b;..." en orden. Un movimiento sustituye al del mismo tipo que quedó al final sin enviar;
    // con 32 sin enviar (enlace atascado) lo nuevo se descarta, salvo un final (soltar o "fuera"): entonces quedan solo los finales, el último de cada
    // tipo (nunca un botón ni un hover pegado en Android, y la línea no crece).
    internal static string SumarRaton(string pendiente, string valor)
    {
        if (pendiente == null) return valor;
        int i = pendiente.LastIndexOf(';') + 1; string m = Movimiento(valor);
        if (m != null && m == Movimiento(pendiente.Substring(i))) return pendiente.Substring(0, i) + valor;
        // Una pulsación solo entra con sitio para su movimiento y su final (30): si no, la compactación de abajo podría quitarla con su final dentro.
        // shortcut: con la cola llena el agente lleva más de 30 eventos parado; si llega a verse, reservar por pulsación pendiente.
        if (pendiente.Split(';').Length < (valor.StartsWith("izq,") && valor.EndsWith(",0") || valor.StartsWith("der,") && valor.EndsWith(",1") ? 30 : 32)) return pendiente + ";" + valor;
        if (!Final(valor)) return pendiente;
        return string.Join(";", pendiente.Split(';').Where(Final).GroupBy(v => v.Split(',')[0]).Select(g => g.Last()).Concat(new[] { valor }));
    }
    static bool Final(string v) { return v == "fuera" || v.StartsWith("der,") && v.EndsWith(",0") || v.StartsWith("izq,") && (v.EndsWith(",2") || v.EndsWith(",3")); }   // 3: cancelado
    static string Movimiento(string v) { return v.StartsWith("sobre,") ? "sobre" : v.StartsWith("izq,") && v.EndsWith(",1") ? "izq" : null; }
    internal static bool Raton(string valor)   // false: no sale (sin agente, o la cola llena lo descartó)
    {
        string r;
        lock (cerrojo) { if (cliente == null) return false; pendientes["raton"] = r = SumarRaton((string)pendientes["raton"], valor); }   // sin dedup: dos clics iguales son dos clics
        hayPendientes.Set();
        return r.EndsWith(valor);
    }
    // Último "1|0" pedido (con cerrojo): se guarda hasta que el escritor escribe en el socket de la conexión vigente ese mismo pedido (misma generación); si la conexión cae antes (cola
    // borrada, Visor oculto, escritura fallida) sale otra vez al reconectar (quitar el teclado con la VM en pausa). El último gana.
    static string escritorioPedido; static int escritorioGen, escritorioEscrito = -1; static TcpClient escritorioPor;   // la generación cambia con cada pedido; se suelta el último escrito solo cuando el agente responde por esa conexión con lo pedido. Escrito no es recibido: tras la pausa un socket muerto acepta la escritura (fallo E4)
    internal static void PedirEscritorio(string v)
    {
        lock (cerrojo) { escritorioPedido = v; escritorioGen++; if (cliente == null) return; pendientes["escritorio"] = v; }   // sin dedup: lo observado lo dice el agente
        hayPendientes.Set();
    }

    // Rueda (F7/plan/scroll_trackpad.md): "rueda x,y,meta v,h". Lo que aún no salió del mismo punto se suma (nunca se pierde recorrido); otro punto, otra línea.
    internal static string SumarRueda(string anterior, int v, int h)
    {
        if (anterior != null) { var p = anterior.Split(','); v += int.Parse(p[0]); h += int.Parse(p[1]); }
        return Math.Max(-32767, Math.Min(32767, v)) + "," + Math.Max(-32767, Math.Min(32767, h));
    }
    internal static void Rueda(int x, int y, int meta, int v, int h)
    {
        string k = "rueda " + x + "," + y + "," + meta;
        lock (cerrojo) { if (cliente == null) return; pendientes[k] = SumarRueda((string)pendientes[k], v, h); }
        hayPendientes.Set();
    }

    static void Escritor()
    {
        while (hayPendientes.WaitOne())
            while (true)
            {
                string linea = null; TcpClient c; int gen;
                lock (cerrojo)
                {
                    if (!Enlace.Activo || pendientes.Count == 0 || cliente == null) break;
                    foreach (System.Collections.DictionaryEntry e in pendientes) { linea = e.Key + " " + e.Value; break; }
                    pendientes.RemoveAt(0);
                    c = cliente; gen = escritorioGen;
                    if (linea.StartsWith("escritorio ")) { escritorioEscrito = gen; escritorioPor = c; }   // antes de escribir: la respuesta puede llegar antes de que este hilo vuelva (Gemini r1)
                    int espacio = linea.IndexOf(' ');
                    if (linea.Substring(0, espacio) != "flotar" && linea.Substring(0, espacio) != "split")
                        ultimo[linea.Substring(0, espacio)] = linea.Substring(espacio + 1);
                }
                try
                {
                    var b = Encoding.ASCII.GetBytes(linea + "\n"); c.GetStream().Write(b, 0, b.Length);
                    Trace.WriteLine("-> " + Resumen(linea));
                }
                catch (Exception)
                {
                    lock (cerrojo) { if (cliente == c) cliente = null; if (escritorioPor == c) escritorioPor = null; }
                    c.Close();
                }
            }
    }

    static void EnviarVol(float f, bool mudo) { Enviar("vol", (mudo ? 0 : (int)Math.Round(f * 100)).ToString()); }

    static void EnviarVolActual()
    {
        try { float f; bool m; vol.GetMasterVolumeLevelScalar(out f); vol.GetMute(out m); EnviarVol(f, m); } catch (Exception) { }
    }

    static void EnviarBrillo()
    {
        try { using (var b = new ManagementObjectSearcher(@"root\wmi", "SELECT CurrentBrightness FROM WmiMonitorBrightness")) foreach (var o in b.Get()) Enviar("bri", Convert.ToString(o["CurrentBrightness"])); }
        catch (Exception) { }
    }

    [DllImport("kernel32.dll")] static extern ushort GetUserDefaultUILanguage();
    [DllImport("icu.dll", CharSet = CharSet.Unicode)] static extern int ucal_getTimeZoneIDForWindowsID(string winid, int largo, string region, StringBuilder id, int capacidad, ref int error);
    static void EnviarRegion()
    {
        try
        {   // Android va en el idioma elegido al instalar; si no es el de Windows, con la región de Windows (p. ej. en-MX: inglés con formatos de México)
            var c = new System.Globalization.CultureInfo(GetUserDefaultUILanguage());
            Enviar("idioma", Idioma.Elegido == null || Idioma.Elegido == c.TwoLetterISOLanguageName ? c.Name
                : Idioma.Elegido + "-" + System.Globalization.RegionInfo.CurrentRegion.TwoLetterISORegionName);
        }
        catch (Exception) { }
        try
        {
            TimeZoneInfo.ClearCachedData();
            string w = TimeZoneInfo.Local.Id;
            var id = new StringBuilder(64); int error = 0;
            int n = ucal_getTimeZoneIDForWindowsID(w, w.Length, null, id, id.Capacity, ref error);
            if (error <= 0 && n > 0) Enviar("zona", id.ToString(0, n));
        }
        catch (Exception) { }
    }

    static void EnviarAhorro()
    {
        try { Enviar("ahorro", Windows.System.Power.PowerManager.EnergySaverStatus == Windows.System.Power.EnergySaverStatus.On ? "on" : "off"); }
        catch (Exception) { }
    }

    static void EnviarRadio(Radio r)
    {
        if (r.Kind == RadioKind.WiFi || r.Kind == RadioKind.Bluetooth)
            Enviar(r.Kind == RadioKind.WiFi ? "wifi" : "bt", r.State == RadioState.On ? "on" : "off");
    }

    static void Altavoz()
    {
        lock (avisoVol)
        {
            IMMDevice d; object o;
            enumerador.GetDefaultAudioEndpoint(0, 0, out d);
            var iid = typeof(IAudioEndpointVolume).GUID;
            d.Activate(ref iid, 23, IntPtr.Zero, out o);
            var nuevo = (IAudioEndpointVolume)o;
            nuevo.RegisterControlChangeNotify(avisoVol);
            if (vol != null) try { vol.UnregisterControlChangeNotify(avisoVol); } catch (Exception) { }
            vol = nuevo;
            EnviarVolActual();
        }
    }

    class AvisoVolumen : IAudioEndpointVolumeCallback
    {
        public int OnNotify(IntPtr d)
        {
            if ((Guid)Marshal.PtrToStructure(d, typeof(Guid)) != propio)
                EnviarVol(BitConverter.ToSingle(BitConverter.GetBytes(Marshal.ReadInt32(d, 20)), 0), Marshal.ReadInt32(d, 16) != 0);
            return 0;
        }
    }

    class AvisoDispositivo : IMMNotificationClient
    {
        public int OnDeviceStateChanged(string id, int estado) { return 0; }
        public int OnDeviceAdded(string id) { return 0; }
        public int OnDeviceRemoved(string id) { return 0; }
        public int OnDefaultDeviceChanged(int flujo, int rol, string id)
        {
            if (flujo == 0 && rol == 0) ThreadPool.QueueUserWorkItem(x => { try { Altavoz(); } catch (Exception) { } });
            return 0;
        }
        public int OnPropertyValueChanged(string id, ClavePropiedad k) { return 0; }
    }

    [ComImport, Guid("BCDE0395-E52F-467C-8E3D-C4579291692E")] class MMDeviceEnumerator { }

    [ComImport, Guid("A95664D2-9614-4F35-A746-DE8DB63617E6"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IMMDeviceEnumerator
    {
        void EnumAudioEndpoints();
        void GetDefaultAudioEndpoint(int flujo, int rol, out IMMDevice d);
        void GetDevice();
        void RegisterEndpointNotificationCallback(IMMNotificationClient c);
    }

    [ComImport, Guid("D666063F-1587-4E43-81F1-B948E807363F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IMMDevice { void Activate(ref Guid iid, int ctx, IntPtr p, [MarshalAs(UnmanagedType.IUnknown)] out object o); }

    [ComImport, Guid("5CDF2C82-841E-4546-9722-0CF74078229A"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IAudioEndpointVolume
    {
        void RegisterControlChangeNotify(IAudioEndpointVolumeCallback c);
        void UnregisterControlChangeNotify(IAudioEndpointVolumeCallback c);
        void GetChannelCount();
        void SetMasterVolumeLevel();
        void SetMasterVolumeLevelScalar(float v, ref Guid contexto);
        void GetMasterVolumeLevel();
        void GetMasterVolumeLevelScalar(out float v);
        void SetChannelVolumeLevel();
        void SetChannelVolumeLevelScalar();
        void GetChannelVolumeLevel();
        void GetChannelVolumeLevelScalar();
        void SetMute([MarshalAs(UnmanagedType.Bool)] bool m, ref Guid contexto);
        void GetMute([MarshalAs(UnmanagedType.Bool)] out bool m);
    }

    [ComImport, Guid("657804FA-D6AD-4496-8A60-352752AF4F89"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IAudioEndpointVolumeCallback { [PreserveSig] int OnNotify(IntPtr datos); }

    [ComImport, Guid("7991EEC9-7E89-4D85-8390-6C703CEC60C0"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IMMNotificationClient
    {
        [PreserveSig] int OnDeviceStateChanged([MarshalAs(UnmanagedType.LPWStr)] string id, int estado);
        [PreserveSig] int OnDeviceAdded([MarshalAs(UnmanagedType.LPWStr)] string id);
        [PreserveSig] int OnDeviceRemoved([MarshalAs(UnmanagedType.LPWStr)] string id);
        [PreserveSig] int OnDefaultDeviceChanged(int flujo, int rol, [MarshalAs(UnmanagedType.LPWStr)] string id);
        [PreserveSig] int OnPropertyValueChanged([MarshalAs(UnmanagedType.LPWStr)] string id, ClavePropiedad k);
    }

    public struct ClavePropiedad { public Guid fmtid; public int pid; }
}

// Música de Android en los controles multimedia de Windows (panel de volumen, pantalla de bloqueo, teclas multimedia y
// auriculares): SystemMediaTransportControls de la ventana del visor (interop Win32, como Chrome). Del launcher por 4445
// (IslaOyente.mediaAWindows), solo al cambiar: "media <play|pause|off> <pos ms> <dur ms> <título> <artista> [<carátula JPEG>]"
// (base64 UTF-8 o "-"; sin el último campo, la carátula sigue). Los botones vuelven: "media play|pause|next|prev|seek <ms>";
// "media ?" pide todo (al conectar y al reanudar la VM). Solo con Android delante (también con Windows bloqueado); se quita
// al pausar la VM o perder la conexión. Con el visor delante el gancho de teclado ya manda las teclas multimedia a Android
// y se las come: nunca llegan por los dos caminos.
static class MusicaCompartida
{
    [ComImport, Guid("ddb0472d-c911-4a1f-86d9-dc3d71a95f5a"), InterfaceType(ComInterfaceType.InterfaceIsIInspectable)]
    interface ISystemMediaTransportControlsInterop { [return: MarshalAs(UnmanagedType.IInspectable)] object GetForWindow(IntPtr ventana, [In] ref Guid iid); }
    internal static volatile Action<string> Escribir;   // al launcher; null = sin conexión
    static SynchronizationContext ui; static IntPtr ventana;
    static Windows.Media.SystemMediaTransportControls smtc;   // solo en el hilo de la ventana
    static bool completo;   // false tras quitar (carátula borrada): la próxima línea sin carátula la pide otra vez

    public static void Iniciar(IntPtr h) { ui = SynchronizationContext.Current; ventana = h; }   // en el hilo de la ventana
    public static void Pedir() { Mandar("?"); }
    static void Mandar(string orden) { var w = Escribir; if (w != null) try { w("media " + orden); } catch (Exception) { } }

    internal sealed class Pista { public string Estado, Titulo, Artista; public long Pos, Dur; public bool ConCaratula; public byte[] Jpg; }

    /// <summary>Valida y descifra una línea "media": null si no cumple el formato (frontera de confianza: viene de Android).</summary>
    internal static Pista Leer(string l)
    {
        var p = l.Split(' '); var r = new Pista();
        if (p.Length < 6 || p.Length > 7 || p[0] != "media" || (p[1] != "play" && p[1] != "pause" && p[1] != "off")
            || !long.TryParse(p[2], out r.Pos) || !long.TryParse(p[3], out r.Dur) || r.Pos < 0 || r.Dur < 0 || r.Dur > 864000000000) return null;
        r.Estado = p[1]; r.ConCaratula = p.Length == 7;
        try
        {
            r.Titulo = Texto(p[4]); r.Artista = Texto(p[5]);
            if (r.ConCaratula && p[6] != "-") r.Jpg = Convert.FromBase64String(p[6]);
        }
        catch (FormatException) { return null; }
        if (r.Jpg != null && (r.Jpg.Length < 3 || r.Jpg[0] != 0xFF || r.Jpg[1] != 0xD8 || r.Jpg[2] != 0xFF)) r.Jpg = null;   // solo JPEG
        return r;
    }
    static string Texto(string b)
    {
        if (b == "-") return "";
        string t = System.Text.RegularExpressions.Regex.Replace(Encoding.UTF8.GetString(Convert.FromBase64String(b)), @"\p{C}+", " ").Trim();
        return t.Length > 200 ? t.Substring(0, 200) : t;   // Android manda 120 como mucho
    }

    internal static int Autoprueba()
    {
        var a = Leer("media play 1000 200000 SG9sYQ== - /9j/"); var b = Leer("media pause 5 0 - QQo=");
        bool ok = a != null && a.Estado == "play" && a.Pos == 1000 && a.Dur == 200000 && a.Titulo == "Hola" && a.Artista == "" && a.ConCaratula && a.Jpg != null
            && b != null && !b.ConCaratula && b.Artista == "A" && Leer("media off 0 0 - - -").Jpg == null
            && Leer("media play 1 2 - - iVBO").Jpg == null   // PNG: no
            && Leer("media stop 0 0 - -") == null && Leer("media play -1 0 - -") == null && Leer("media play 0 0 ### -") == null
            && Leer("media play 0 0 -") == null && Leer("media play 0 0 - - - x") == null && Leer("aviso 0 0 - -") == null;
        return ok ? 0 : 1;
    }

    internal static void Linea(string l)   // hilo del launcher (línea ya acotada)
    {
        var p = Leer(l); var u = ui;
        if (p != null && u != null) u.Post(x => Poner(p), null);
    }

    internal static void Quitar() { var u = ui; if (u != null) u.Post(x => Limpiar(), null); }

    static void Poner(Pista p)
    {
        if (p.Estado == "off" || !Enlace.Activo) { Limpiar(); return; }
        try
        {
            if (smtc == null)
            {
                var iid = new Guid("99FA3FF4-1742-42A6-902E-087D41F965EC");   // ISystemMediaTransportControls
                var f = (ISystemMediaTransportControlsInterop)System.Runtime.InteropServices.WindowsRuntime.WindowsRuntimeMarshal.GetActivationFactory(typeof(Windows.Media.SystemMediaTransportControls));
                smtc = (Windows.Media.SystemMediaTransportControls)f.GetForWindow(ventana, ref iid);
                smtc.IsPlayEnabled = smtc.IsPauseEnabled = smtc.IsNextEnabled = smtc.IsPreviousEnabled = true;
                smtc.ButtonPressed += (s, e) =>
                {
                    var t = e.Button;
                    if (t == Windows.Media.SystemMediaTransportControlsButton.Play) Mandar("play");
                    else if (t == Windows.Media.SystemMediaTransportControlsButton.Pause) Mandar("pause");
                    else if (t == Windows.Media.SystemMediaTransportControlsButton.Next) Mandar("next");
                    else if (t == Windows.Media.SystemMediaTransportControlsButton.Previous) Mandar("prev");
                };
                smtc.PlaybackPositionChangeRequested += (s, e) => Mandar("seek " + (long)Math.Max(0, e.RequestedPlaybackPosition.TotalMilliseconds));
            }
            if (!p.ConCaratula && !completo) Pedir();
            completo |= p.ConCaratula;
            smtc.IsEnabled = true;
            smtc.PlaybackStatus = p.Estado == "play" ? Windows.Media.MediaPlaybackStatus.Playing : Windows.Media.MediaPlaybackStatus.Paused;
            var d = smtc.DisplayUpdater;
            if (d.Type != Windows.Media.MediaPlaybackType.Music) d.Type = Windows.Media.MediaPlaybackType.Music;
            d.MusicProperties.Title = p.Titulo; d.MusicProperties.Artist = p.Artista;
            if (p.ConCaratula && p.Jpg == null) d.Thumbnail = null;
            else if (p.ConCaratula)
            {
                // Un flujo de WinRT de verdad: con MemoryStream.AsRandomAccessStream() Windows dejaba la carátula vacía (medido).
                var ras = new Windows.Storage.Streams.InMemoryRandomAccessStream();
                ras.WriteAsync(System.Runtime.InteropServices.WindowsRuntime.WindowsRuntimeBufferExtensions.AsBuffer(p.Jpg)).AsTask().Wait();
                ras.Seek(0);
                d.Thumbnail = Windows.Storage.Streams.RandomAccessStreamReference.CreateFromStream(ras);
            }
            d.Update();
            var tl = new Windows.Media.SystemMediaTransportControlsTimelineProperties();
            tl.EndTime = tl.MaxSeekTime = TimeSpan.FromMilliseconds(p.Dur);
            tl.Position = TimeSpan.FromMilliseconds(Math.Min(p.Pos, p.Dur));
            smtc.UpdateTimelineProperties(tl);
        }
        catch (Exception e) { Trace.WriteLine("música: " + e.Message); }
    }

    static void Limpiar()   // hilo de la ventana
    {
        completo = false;
        if (smtc == null) return;
        try { smtc.PlaybackStatus = Windows.Media.MediaPlaybackStatus.Closed; smtc.DisplayUpdater.ClearAll(); smtc.DisplayUpdater.Update(); smtc.IsEnabled = false; }
        catch (Exception e) { Trace.WriteLine("música: " + e.Message); }
    }
}

// Redes Wi-Fi de Windows para el launcher (mantener pulsado Wi-Fi en los ajustes rápidos; pedido 19/11). Android sale por
// Windows, así que elegir red es cambiar la de Windows. Órdenes por 4445: "wifi lista", "wifi buscar" (lista + nueva búsqueda),
// "wifi conectar <ssid hex>" (solo redes a la vista con perfil guardado en Windows) y "wifi panel" (el panel de redes de
// Windows: ahí se escribe la contraseña de una red nueva; nunca pasa por aquí). Respuesta: "wifi inicio", "wifi <ssid hex> <señal 0-100>
// <c|g|n><s|a>" por red (conectada/guardada/nueva, segura/abierta) y "wifi fin"; "wifi error" si no pudo pedir la conexión. API nativa de WLAN (wlanapi.dll):
// learn.microsoft.com/windows/win32/api/wlanapi (WLAN_AVAILABLE_NETWORK = 628 bytes; desplazamientos de wlanapi.h).
static class WifiWindows
{
    [DllImport("wlanapi.dll")] static extern int WlanOpenHandle(uint version, IntPtr r, out uint negociada, out IntPtr h);
    [DllImport("wlanapi.dll")] static extern int WlanCloseHandle(IntPtr h, IntPtr r);
    [DllImport("wlanapi.dll")] static extern int WlanEnumInterfaces(IntPtr h, IntPtr r, out IntPtr lista);
    [DllImport("wlanapi.dll")] static extern int WlanGetAvailableNetworkList(IntPtr h, ref Guid interfaz, uint banderas, IntPtr r, out IntPtr lista);
    [DllImport("wlanapi.dll")] static extern int WlanScan(IntPtr h, ref Guid interfaz, IntPtr ssid, IntPtr ie, IntPtr r);
    [DllImport("wlanapi.dll")] static extern int WlanConnect(IntPtr h, ref Guid interfaz, ref Conexion c, IntPtr r);
    [DllImport("wlanapi.dll")] static extern void WlanFreeMemory(IntPtr p);
    [StructLayout(LayoutKind.Sequential)] struct Conexion { public int modo; [MarshalAs(UnmanagedType.LPWStr)] public string perfil; public IntPtr ssid, bssids; public int tipoBss, banderas; }
    class Red { public string hex, perfil; public int calidad, tipoBss; public bool conectada, segura; }

    static string Hex(byte[] b) { var s = new StringBuilder(); foreach (byte x in b) s.Append(x.ToString("x2")); return s.ToString(); }

    // Redes a la vista del primer adaptador Wi-Fi, una por SSID (Windows repite la que tiene perfil): la conectada, las guardadas y el resto por señal.
    static List<Red> Redes(IntPtr h, out Guid interfaz)
    {
        var redes = new Dictionary<string, Red>(); interfaz = Guid.Empty;
        IntPtr li, lr;
        if (WlanEnumInterfaces(h, IntPtr.Zero, out li) != 0) return new List<Red>();
        try
        {
            if (Marshal.ReadInt32(li) < 1) return new List<Red>();
            interfaz = (Guid)Marshal.PtrToStructure(li + 8, typeof(Guid));   // WLAN_INTERFACE_INFO_LIST: 2 DWORD y la primera interfaz
        }
        finally { WlanFreeMemory(li); }
        if (WlanGetAvailableNetworkList(h, ref interfaz, 0, IntPtr.Zero, out lr) != 0) return new List<Red>();
        try
        {
            int n = Marshal.ReadInt32(lr);
            for (int i = 0; i < n && i < 256; i++)
            {
                IntPtr e = lr + 8 + i * 628;
                int largo = Marshal.ReadInt32(e, 512), banderas = Marshal.ReadInt32(e, 620);   // DOT11_SSID.uSSIDLength, dwFlags (1 conectada, 2 con perfil)
                if (largo < 1 || largo > 32) continue;   // red oculta
                var ssid = new byte[largo]; Marshal.Copy(e + 516, ssid, 0, largo);
                var r = new Red { hex = Hex(ssid), perfil = (banderas & 2) != 0 ? Marshal.PtrToStringUni(e) : null, calidad = Math.Max(0, Math.Min(100, Marshal.ReadInt32(e, 604))), tipoBss = Marshal.ReadInt32(e, 548),
                                  conectada = (banderas & 1) != 0, segura = Marshal.ReadInt32(e, 608) != 0 };
                Red v;
                if (!redes.TryGetValue(r.hex, out v) || r.conectada && !v.conectada || r.perfil != null && v.perfil == null) redes[r.hex] = r;
            }
        }
        finally { WlanFreeMemory(lr); }
        var l = new List<Red>(redes.Values);
        l.Sort((a, b) => a.conectada != b.conectada ? (a.conectada ? -1 : 1) : (a.perfil != null) != (b.perfil != null) ? (a.perfil != null ? -1 : 1) : b.calidad - a.calidad);
        return l;
    }

    internal static void Linea(string l, Action<string> escribir)
    {
        if (l == "wifi panel") { try { Process.Start(new ProcessStartInfo("ms-availablenetworks:") { UseShellExecute = true }); } catch (Exception e) { Trace.WriteLine("wifi panel: " + e.Message); } return; }
        bool conectar = l.StartsWith("wifi conectar ");
        if (l != "wifi lista" && l != "wifi buscar" && !conectar) return;
        uint v; IntPtr h = IntPtr.Zero;
        try
        {
            if (!conectar && escribir != null) escribir("wifi inicio");   // lista nueva: el launcher tira una a medias
            Guid g = Guid.Empty; var redes = WlanOpenHandle(2, IntPtr.Zero, out v, out h) == 0 ? Redes(h, out g) : new List<Red>();   // sin WLAN: lista vacía
            if (conectar)
            {
                // Viene de Android: solo una red que Windows ve ahora y de la que ya guarda perfil (él pone la clave, no nosotros).
                var r = redes.Find(x => x.hex == l.Substring(14) && x.perfil != null);
                var c = new Conexion { modo = 0 /* wlan_connection_mode_profile */, perfil = r == null ? null : r.perfil, tipoBss = r == null ? 0 : r.tipoBss /* el del perfil: con otro, WlanConnect puede fallar */ };
                int k = r == null ? -1 : WlanConnect(h, ref g, ref c, IntPtr.Zero);
                if (k != 0 && escribir != null) escribir("wifi error");   // el launcher lo dice
                return;
            }
            if (escribir != null)
            {
                for (int i = 0; i < redes.Count && i < 24; i++)
                    escribir("wifi " + redes[i].hex + " " + redes[i].calidad + " " + (redes[i].conectada ? "c" : redes[i].perfil != null ? "g" : "n") + (redes[i].segura ? "s" : "a"));
                escribir("wifi fin");
            }
            if (l == "wifi buscar" && g != Guid.Empty) WlanScan(h, ref g, IntPtr.Zero, IntPtr.Zero, IntPtr.Zero);
        }
        catch (Exception e) { Trace.WriteLine("wifi: " + e.Message); }   // launcher desconectado a media lista
        finally { if (h != IntPtr.Zero) WlanCloseHandle(h, IntPtr.Zero); }
    }
}

// Textos en dos idiomas, juntos donde se usan. Manda el idioma elegido al instalar (HKCU\Software\SurfaceDual, "Idioma" = es|en);
// sin él, el de Windows: español si Windows está en español y, si no, inglés.
static class Idioma
{
    public static readonly string Elegido = Leer();   // null = no se eligió (instalación anterior a la pregunta)
    public static readonly bool En = Elegido != null ? Elegido == "en" : System.Globalization.CultureInfo.CurrentUICulture.TwoLetterISOLanguageName != "es";
    static string Leer() { try { string v = Microsoft.Win32.Registry.GetValue(@"HKEY_CURRENT_USER\Software\SurfaceDual", "Idioma", null) as string; return v == "es" || v == "en" ? v : null; } catch (Exception) { return null; } }
    public static string T(string es, string en) { return En ? en : es; }
}
