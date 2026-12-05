// Fondo de Windows en Android (F7/plan/escritorio_112_tandaFG.md, diseño §9 de escritorio_112_diseno.md).
//  - El launcher lo pide por 4445 con "fondo <sha16|->" (el que ya tiene, o "-"). Desde entonces, en esa conexión, el Visor le manda el fondo actual
//    si es otro y, después, cada vez que Windows lo cambia: "fondo <sha16> <i>/<n> <base64 de 24 KB como mucho>" (i de 0 a n-1). Es el JPEG del fondo
//    tal cual si el launcher lo acepta (<= 4 MB, <= 8192 px por lado, <= 40 MP); si no, recodificado a 2880x1920 (recorte "rellenar", calidad 85).
//    sha16 son los 16 primeros hex del SHA-256 de esos bytes.
//  - Trozos porque la conexión la comparte la cortina con SendTimeout = 100 ms: una línea de 1 MB la bloquearía; entre trozo y trozo se suelta el cerrojo.
//  - Sin sondeo: UserPreferenceChanged(Desktop) (WM_SETTINGCHANGE con SPI_SETDESKWALLPAPER) y la carpeta Themes (Spotlight y presentación reescriben
//    TranscodedWallpaper), agrupados 2 s. Sin pedido del launcher no se hace nada (ni leer ni codificar).
//  - Privacidad: la imagen y su ruta solo van al launcher de la VM; nunca a registros.
using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;

static class Fondo
{
    const int Ancho = 2880, Alto = 1920, Trozo = 24 * 1024;   // 24 KB = 32 768 caracteres de base64: el launcher acepta líneas de 33 000
    static volatile Action<string> escribir;
    static volatile Action cortar;
    static volatile string tiene;   // sha16 que dijo tener el launcher de esta conexión; null = no lo pidió
    static volatile bool cambio;
    static int fallos;   // envíos cortados seguidos: espera creciente (VM recién reanudada y lenta), sin bucle de reconexiones
    static string clave, sha; static byte[] jpeg;   // caché del hilo de trabajo: solo se recodifica si cambia el archivo
    static readonly AutoResetEvent trabajo = new AutoResetEvent(false);
    static FileSystemWatcher vigia;   // vivo mientras viva el Visor
    static readonly string Temas = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), @"Microsoft\Windows\Themes");

    internal static void Iniciar()
    {
        Microsoft.Win32.SystemEvents.UserPreferenceChanged += (s, e) => { if (e.Category == Microsoft.Win32.UserPreferenceCategory.Desktop) Cambio(); };
        try
        {
            vigia = new FileSystemWatcher(Temas, "TranscodedWallpaper*") { NotifyFilter = NotifyFilters.LastWrite | NotifyFilters.FileName | NotifyFilters.Size };
            vigia.Changed += (s, e) => Cambio(); vigia.Created += (s, e) => Cambio(); vigia.Renamed += (s, e) => Cambio();
            vigia.EnableRaisingEvents = true;
        }
        catch (Exception) { }   // sin la carpeta: queda el aviso de Windows
        new Thread(Hilo) { IsBackground = true, Priority = ThreadPriority.BelowNormal }.Start();
    }
    static void Cambio() { if (tiene == null) return; cambio = true; trabajo.Set(); }   // nadie lo quiere: ni despertar (la caché mira la fecha del archivo)

    // Conexión nueva con el launcher (o null al perderla): hasta que pida, nada.
    internal static void Conectado(Action<string> e, Action c) { tiene = null; cortar = c; escribir = e; }
    // "fondo <sha16|->" del launcher: lo que tiene; si no coincide con el de Windows, se le manda. "fondo no": ya no lo sigue, nada más en esta conexión.
    internal static void Pedido(string l)
    {
        if (!System.Text.RegularExpressions.Regex.IsMatch(l, "^fondo (-|no|[0-9a-f]{16})$")) return;
        if (l == "fondo no") { tiene = null; return; }
        tiene = l.Substring(6); trabajo.Set();
    }

    static void Hilo()
    {
        while (trabajo.WaitOne())
        {
            if (cambio) { Thread.Sleep(2000); cambio = false; }   // un cambio llega como ráfaga de avisos: uno solo
            var e = escribir; string t = tiene;
            if (e == null || t == null) continue;
            try { if (!Preparar() || sha == t) continue; }
            catch (Exception) { continue; }   // imagen ilegible o a medio escribir: el siguiente aviso lo reintenta
            if (fallos > 0) { Thread.Sleep(Math.Min(fallos, 6) * 10000); if (escribir != e || tiene != t) continue; }
            // "fondo no" o una conexión nueva a mitad: se para y no se da por entregado
            try { foreach (string l in Lineas(jpeg, sha)) { if (escribir != e || tiene != t) break; e(l); } if (escribir == e && Interlocked.CompareExchange(ref tiene, sha, t) == t) fallos = 0; }
            catch (Exception) { if (escribir == e) { fallos++; cortar?.Invoke(); } }   // trozo a medias: conexión nueva (el launcher descarta lo incompleto y vuelve a pedir)
        }
    }

    internal static System.Collections.Generic.IEnumerable<string> Lineas(byte[] b, string s)
    {
        int n = (b.Length + Trozo - 1) / Trozo;
        for (int i = 0; i < n; i++) yield return "fondo " + s + " " + i + "/" + n + " " + Convert.ToBase64String(b, i * Trozo, Math.Min(Trozo, b.Length - i * Trozo));
    }

    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern bool SystemParametersInfo(int accion, int tam, StringBuilder ruta, int ini);
    // El archivo del fondo, o null con color sólido. Con Spotlight o presentación Windows escribe la imagen en curso en TranscodedWallpaper; con una
    // imagen fija, también (al elegirla): la más reciente de las dos es la que se ve. shortcut: un fondo para todos los monitores (la Surface sola);
    // con fondos distintos por monitor, IDesktopWallpaper::GetWallpaper del monitor de la Surface.
    static string Ruta()
    {
        if ((Microsoft.Win32.Registry.GetValue(@"HKEY_CURRENT_USER\Software\Microsoft\Windows\CurrentVersion\Explorer\Wallpapers", "BackgroundType", 0) as int?) == 1) return null;
        var spi = new StringBuilder(260);
        SystemParametersInfo(0x73, spi.Capacity, spi, 0);   // SPI_GETDESKWALLPAPER
        return new[] { spi.ToString(), Path.Combine(Temas, "TranscodedWallpaper") }.Where(File.Exists).OrderByDescending(File.GetLastWriteTimeUtc).FirstOrDefault();
    }

    static bool Preparar()
    {
        string ruta = Ruta();
        if (ruta == null) return false;
        var f = new FileInfo(ruta);
        if (f.Length > 64 << 20) return false;   // ningún fondo real pesa tanto: no se carga en memoria
        string k = ruta + "|" + f.Length + "|" + f.LastWriteTimeUtc.Ticks;
        if (k == clave) return true;
        byte[] bytes = File.ReadAllBytes(ruta);
        using (var src = Image.FromStream(new MemoryStream(bytes), false, false))   // sin validar: solo la cabecera hasta dibujar
        {
            // Ya es un JPEG que el launcher acepta (Spotlight y TranscodedWallpaper lo son): tal cual, sin decodificar ni recodificar (~2 s de CPU menos).
            if (src.RawFormat.Guid == ImageFormat.Jpeg.Guid && bytes.Length <= 4 << 20 && src.Width <= 8192 && src.Height <= 8192 && (long)src.Width * src.Height <= 40000000)
                jpeg = bytes;
            else if (src.Width <= 16384 && src.Height <= 16384) jpeg = Recodificar(src);
            else return false;
        }
        using (var h = System.Security.Cryptography.SHA256.Create()) sha = BitConverter.ToString(h.ComputeHash(jpeg), 0, 8).Replace("-", "").ToLowerInvariant();
        clave = k;
        return true;
    }

    static byte[] Recodificar(Image src)
    {
        using (var dst = new Bitmap(Ancho, Alto, PixelFormat.Format24bppRgb))
        {
            float s = Math.Max((float)Ancho / src.Width, (float)Alto / src.Height), w = Ancho / s, h = Alto / s;   // la parte de la fuente que cabe ("rellenar")
            using (var g = Graphics.FromImage(dst))
            using (var bordes = new ImageAttributes())
            {
                g.InterpolationMode = InterpolationMode.HighQualityBicubic; g.PixelOffsetMode = PixelOffsetMode.HighQuality;
                bordes.SetWrapMode(WrapMode.TileFlipXY);   // sin halo en los bordes
                g.DrawImage(src, new Rectangle(0, 0, Ancho, Alto), (src.Width - w) / 2, (src.Height - h) / 2, w, h, GraphicsUnit.Pixel, bordes);
            }
            var p = new EncoderParameters(1); p.Param[0] = new EncoderParameter(System.Drawing.Imaging.Encoder.Quality, 85L);
            using (var o = new MemoryStream()) { dst.Save(o, ImageCodecInfo.GetImageEncoders().First(c => c.FormatID == ImageFormat.Jpeg.Guid), p); return o.ToArray(); }
        }
    }

    internal static int Autoprueba()
    {
        var b = new byte[Trozo * 2 + 5]; new Random(7).NextBytes(b);
        var l = Lineas(b, "0123456789abcdef").ToList();
        var junto = l.SelectMany(x => Convert.FromBase64String(x.Split(' ')[3])).ToArray();
        bool ok = l.Count == 3 && l[0].StartsWith("fondo 0123456789abcdef 0/3 ") && l[2].StartsWith("fondo 0123456789abcdef 2/3 ") && junto.SequenceEqual(b)
            && l.Max(x => x.Length) <= 33000 && Lineas(new byte[Trozo], "x").Count() == 1;
        tiene = null; Pedido("fondo -"); ok &= tiene == "-"; Pedido("fondo 0123456789abcdef"); ok &= tiene == "0123456789abcdef";
        Pedido("fondo 0123456789ABCDEF"); Pedido("fondo nada"); Pedido("fondo ../../etc"); Pedido("fondo 0123456789abcde"); ok &= tiene == "0123456789abcdef";
        Pedido("fondo no"); ok &= tiene == null;
        Console.WriteLine(ok ? "fondo OK" : "fondo FALLA"); return ok ? 0 : 1;
    }
}
