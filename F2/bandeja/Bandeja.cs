// Surface Dual en Windows: ícono en la bandeja (y acceso directo "Android" en Inicio, anclable a la barra de tareas)
// para entrar al modo Android sin teclado. Tocar el ícono abre el panel rápido (Panel.cs); Win+Alt+A va directo a Android.
// No sondea: solo reacciona a toques, al atajo y a cambios de postura.
//   Bandeja.exe            residente (arranca con Windows)
//   Bandeja.exe /entrar    abre Android (si ya hay una Bandeja, se lo pide a ella)
// Android corre en una VM de Hyper-V (RutaA\fase4): Entrar avisa al VisorVM residente o arranca VM y visor (iniciar.ps1);
// volver a Windows suspende la VM (pausar.ps1). QEMU se quitó el 16/11 (pedido del usuario).
using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Threading;
using System.Windows.Forms;

static partial class Bandeja   // el panel rápido está en Panel.cs
{
    static readonly string F2 = Path.GetFullPath(Path.Combine(Path.GetDirectoryName(Application.ExecutablePath), "..", ".."));
    [System.Runtime.InteropServices.DllImport("user32.dll")] static extern bool SetProcessDPIAware();
    [System.Runtime.InteropServices.DllImport("user32.dll")] static extern bool SetProcessDpiAwarenessContext(IntPtr c);
    [System.Runtime.InteropServices.DllImport("user32.dll")] static extern IntPtr MonitorFromPoint(Point p, uint banderas);
    [System.Runtime.InteropServices.DllImport("shcore.dll")] static extern int GetDpiForMonitor(IntPtr m, int tipo, out uint x, out uint y);
    // Escala (1 = 96 ppp) del monitor que contiene el punto: con Per-Monitor V2 el panel y los diálogos salen nítidos también en un monitor externo.
    internal static float EscalaEn(Point p, float porOmision)
    {
        try { uint x, y; if (GetDpiForMonitor(MonitorFromPoint(p, 2 /* el más cercano */), 0, out x, out y) == 0 && x > 0) return x / 96f; } catch (Exception) { }
        return porOmision;
    }
    // EcoQoS: la Bandeja vive siempre y casi siempre está quieta; en los núcleos eficientes gasta menos. Se quita mientras el panel está abierto (su animación pide cuadros a tiempo).
    [System.Runtime.InteropServices.StructLayout(System.Runtime.InteropServices.LayoutKind.Sequential)] struct Estrangular { public uint version, control, estado; }
    [System.Runtime.InteropServices.DllImport("kernel32.dll", SetLastError = true)] static extern bool SetProcessInformation(IntPtr h, int clase, ref Estrangular info, int tam);
    internal static void Eco(bool si)
    {
        var e = new Estrangular { version = 1, control = 1, estado = si ? 1u : 0u };   // ProcessPowerThrottling, EXECUTION_SPEED
        try { SetProcessInformation(Process.GetCurrentProcess().Handle, 4, ref e, System.Runtime.InteropServices.Marshal.SizeOf(e)); } catch (Exception) { }
    }
    // Movimiento Fluent de Windows 11 (Microsoft Learn, timing-and-easing): 167 ms rápido, 250 ms normal; entrada (0,0,0,1). Una sola definición; el launcher de Android tiene la suya (Fluent.java).
    internal static class Fluent
    {
        public const int Rapido = 167, Normal = 250;
        // cubic-bezier(0,0,0,1): x(t)=t^3, y(t)=3t^2-2t^3, así que dado el progreso k del tiempo, t = raíz cúbica de k.
        public static double Entrada(double k) { double t = Math.Pow(Math.Max(0, Math.Min(1, k)), 1.0 / 3); return 3 * t * t - 2 * t * t * t; }
        public static bool Mueve { get { try { return new Windows.UI.ViewManagement.UISettings().AnimationsEnabled; } catch (Exception) { return SystemInformation.UIEffectsEnabled; } } }   // "Efectos de animación" de Windows (Reducir movimiento)
    }
    [STAThread]
    static void Main(string[] a)
    {
        // Per-Monitor V2 (Windows 10 1703+); sin él, el viejo "consciente de DPI": sin esto Windows estira los diálogos y se ven borrosos en la Surface (200 %).
        try { if (!SetProcessDpiAwarenessContext(new IntPtr(-4))) SetProcessDPIAware(); } catch (Exception) { SetProcessDPIAware(); }
        Eco(true);
        if (a.Length > 0 && a[0] == "/probar-pregunta")   // prueba visual del diálogo (sin tocar nada): se cierra solo a los 15 s
        {
            Pregunta.Mostrar(Idioma.T("Teclado quitado", "Keyboard detached"),
                Idioma.T("¿Pasar a Android?\nAndroid está apagado: tarda unos 35 segundos en encender.", "Switch to Android?\nAndroid is off: it takes about 35 seconds to start."),
                Idioma.T("Pasar a Android", "Go to Android"), Idioma.T("Seguir en Windows", "Stay in Windows"),(s, r) => Application.Exit(),
                medio: a.Length > 1 ? Idioma.T("Modo escritorio Android", "Android desktop mode") : null, alMedio: r => Application.Exit());   // "/probar-pregunta 3": con el tercer botón
            Application.Run();
            return;
        }
        if (a.Length > 0 && a[0] == "/autoprueba-escritorio")   // lo recordado al poner el teclado (3 opciones); código de salida = fallos
        {
            int fallos = 0;
            Action<string, string, int> es = (r, medio, esperado) => { if (Recordada(r, "windows", medio) != esperado) fallos++; };
            es("", "escritorio", -1); es("windows", "escritorio", 1); es("escritorio", "escritorio", 2); es("quedarse", "escritorio", 0);
            es("otro", "escritorio", 0); es("escritorio", null, 0);   // sin tercer botón (teclado quitado), "escritorio" no hace nada
            Environment.Exit(fallos);
        }
        if (a.Length > 0 && a[0] == "/probar-aviso")   // prueba visual del aviso de error (un botón + "Ver detalles"); se cierra solo a los 60 s
        {
            ui = new Control(); ui.CreateControl();
            ErrorAlEntrar(Path.GetTempPath());
            Application.Run();
            return;
        }
        if (a.Length > 0 && a[0] == "/probar-panel")   // prueba visual del panel (claro/oscuro): se cierra con Esc o a los 15 s
        {
            PanelRapido.Alternar(a.Length > 1 ? a[1] : null, true);
            var fin = new System.Windows.Forms.Timer { Interval = 15000 };
            fin.Tick += (s, e) => Application.Exit();
            fin.Start();
            Application.Run();
            return;
        }
        if (a.Length > 2 && a[0] == "/probar-actualizacion")   // prueba: <json local> <versión instalada> [manual]; no ejecuta Actualizar.cmd
        {
            pruebaJson = a[1]; VersionInstalada = a[2]; ui = new Control(); ui.CreateControl();
            BuscarActualizacion(a.Length > 3);
            var fin = new System.Windows.Forms.Timer { Interval = 300000 };
            fin.Tick += (s, e) => Application.Exit();
            fin.Start();
            Application.Run();
            return;
        }
        bool entrar = a.Length > 0 && a[0] == "/entrar";
        bool primera;
        var unica = new Mutex(true, "SurfaceDualBandeja", out primera);
        var pedido = new EventWaitHandle(false, EventResetMode.AutoReset, "SurfaceDualEntrar");
        if (!primera) { if (entrar) pedido.Set(); return; }   // ya hay una Bandeja: que ella abra Android
        RestaurarGestos(); RestaurarWindows();
        ThreadPool.QueueUserWorkItem(_ => { try { LimpiarDescargas(); } catch (Exception) { } });   // restos de actualizaciones (Actualizar.cs)

        var icono = aviso = new NotifyIcon { Icon = Icono(), Text = "Surface Dual", Visible = true };
        try   // tras una actualización, la Bandeja nueva lo dice (el cierre de la ventana de pasos no se ve con ella oculta)
        {
            const string kv = @"HKEY_CURRENT_USER\Software\SurfaceDual";
            string antes = Microsoft.Win32.Registry.GetValue(kv, "VersionVista", null) as string;
            bool cambio = antes != VersionInstalada && VersionInstalada != "?";
            if (cambio) Microsoft.Win32.Registry.SetValue(kv, "VersionVista", VersionInstalada);
            if (cambio && antes != null)
                icono.ShowBalloonTip(8000, "Surface Dual", Idioma.T("Surface Dual se actualizó a la versión " + VersionInstalada + ". Sus apps y datos de Android siguen igual.", "Surface Dual was updated to version " + VersionInstalada + ". Your Android apps and data are unchanged."), ToolTipIcon.Info);
        }
        catch (Exception ex) { Trace.WriteLine("versión: " + ex.Message); }
        var menu = new ContextMenuStrip();
        menu.Items.Add(Idioma.T("Abrir Android", "Open Android"), null, (s, e) => Entrar());
        menu.Items.Add(Idioma.T("Apagar Android", "Shut down Android"), null, (s, e) => Apagar());
        var auto = new ToolStripMenuItem(Idioma.T("Preguntar al quitar o poner el teclado", "Ask when the keyboard is detached or attached")) { CheckOnClick = true, Checked = Automatico };
        auto.CheckedChanged += (s, e) => Automatico = auto.Checked;
        menu.Items.Add(auto);
        menu.Items.Add(Idioma.T("Volver a preguntar (olvidar lo recordado)", "Ask again (forget saved choices)"), null, (s, e) => Olvidar());
        // Lo lee VisorVM al suspender: tras este tiempo suspendido, Android se apaga solo y libera sus 12 GB (0 = nunca).
        var autoApagar = new ToolStripMenuItem(Idioma.T("Apagar Android tras 1 hora suspendido", "Shut down Android after 1 hour suspended")) { CheckOnClick = true, Checked = AutoApagar };
        autoApagar.CheckedChanged += (s, e) => AutoApagar = autoApagar.Checked;
        menu.Items.Add(autoApagar);
        var winTab = new ToolStripMenuItem(Idioma.T("Win + Tab cambia entre Windows y Android", "Win + Tab switches between Windows and Android")) { CheckOnClick = true, Checked = WinTabAndroid };
        winTab.CheckedChanged += (s, e) => WinTabAndroid = winTab.Checked;   // apagado: la Vista de tareas de Windows
        menu.Items.Add(winTab);
        menu.Opening += (s, e) => { auto.Checked = Automatico; autoApagar.Checked = AutoApagar; winTab.Checked = WinTabAndroid; };   // el panel también los cambia
        // Estado de Android en el texto del icono, consultado al pasar por encima (sin sondeo).
        int ultimaConsulta = Environment.TickCount - 10000;
        icono.MouseMove += (s, e) =>
        {
            if (Environment.TickCount - ultimaConsulta < 2000) return;
            ultimaConsulta = Environment.TickCount;
            ThreadPool.QueueUserWorkItem(_ =>   // WMI tarda decenas de ms: fuera del hilo de la interfaz; el texto llega para el siguiente paso del puntero
            {
                var est = Estado();
                string t = est == EstadoAndroid.Apagado ? Idioma.T("Surface Dual: Android apagado (no ocupa RAM)", "Surface Dual: Android is off (uses no RAM)")
                       : est == EstadoAndroid.Suspendido ? Idioma.T("Surface Dual: Android en pausa (ocupa " + MemoriaEnUsoGB + " GB)", "Surface Dual: Android is paused (uses " + MemoriaEnUsoGB + " GB)")
                       : est == EstadoAndroid.Encendiendo ? Idioma.T("Surface Dual: Android encendiendo", "Surface Dual: Android is starting") : Idioma.T("Surface Dual: Android activo", "Surface Dual: Android is running");
                try { ui.BeginInvoke((Action)(() => icono.Text = t)); } catch (Exception) { }
            });
        };
        menu.Items.Add(Idioma.T("Buscar actualizaciones", "Check for updates"), null, (s, e) => BuscarActualizacion(true));
        menu.Items.Add(Idioma.T("Salir", "Exit"), null, (s, e) => { icono.Visible = false; Application.Exit(); });
        icono.ContextMenuStrip = menu;
        icono.MouseClick += (s, e) => { if (e.Button == MouseButtons.Left) PanelRapido.Alternar(); };   // panel rápido (Panel.cs)

        ui = new Control(); ui.CreateControl();   // para volver al hilo de la interfaz desde la espera del aviso
        new Thread(() => { while (pedido.WaitOne()) ui.BeginInvoke((Action)Entrar); }) { IsBackground = true }.Start();
        var postura = new Postura();   // quitar/poner el teclado (o doblarlo) cambia de sistema
        var tresDedos = new TresDedos();   // 3 dedos quietos ~0,7 s también cambia de sistema (Gesto.cs, issue #7)
        if (entrar) Entrar();
        Application.Run();
        GC.KeepAlive(unica);
        GC.KeepAlive(tresDedos);
        GC.KeepAlive(postura);   // NativeWindow solo guarda una referencia débil: sin esto el GC la recoge y se pierde la postura
    }

    // Ruta A: Android en una VM propia de Hyper-V (RutaA\fase4\iniciar.ps1 / pausar.ps1).
    static readonly string Fase4 = Path.GetFullPath(Path.Combine(F2, "..", "RutaA", "fase4"));
    // Los scripts de Hyper-V tardan segundos: van a un hilo propio, uno a la vez y en orden de llegada (quitar y poner
    // el teclado rápido no los desordena), sin congelar la bandeja ni el aviso de postura.
    static readonly System.Collections.Concurrent.BlockingCollection<string> cola = CrearCola();
    static System.Collections.Concurrent.BlockingCollection<string> CrearCola()
    {
        var c = new System.Collections.Concurrent.BlockingCollection<string>();
        new Thread(() =>
        {
            foreach (string a in c.GetConsumingEnumerable())
            {
                try
                {
                    // El error se recoge para decírselo al usuario: con las ventanas ocultas, un fallo de iniciar.ps1 no se veía en ningún sitio.
                    // Lectura asíncrona y WaitForExit(ms): no esperan al cierre del pipe, que los procesos hijos que deja vivos heredan (ReadToEnd no volvería).
                    var err = new System.Text.StringBuilder(); var eof = new ManualResetEventSlim();
                    var psi = new ProcessStartInfo("powershell", "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden " + a)
                        { WindowStyle = ProcessWindowStyle.Hidden, CreateNoWindow = true, UseShellExecute = false, RedirectStandardError = true };
                    using (var p = Process.Start(psi))
                    {
                        p.ErrorDataReceived += (s, e) => { if (e.Data == null) eof.Set(); else lock (err) err.AppendLine(e.Data); };
                        p.BeginErrorReadLine();
                        p.WaitForExit(0x7FFFFFFE); eof.Wait(1000);   // las últimas líneas aún pueden venir en camino (Gemini)
                        // exit 1 sin texto = iniciar.ps1 ya avisó él mismo (actualización en curso): no se repite
                        string txt; lock (err) txt = err.ToString();
                        if (p.ExitCode != 0 && a.Contains("iniciar.ps1") && txt.Trim() != "")
                        {
                            string f = Path.Combine(Path.GetTempPath(), "surfacedual_error_" + Guid.NewGuid().ToString("N") + ".txt");   // uno por fallo: el aviso abierto no se pisa
                            File.WriteAllText(f, DateTime.Now.ToString("o") + "\r\n" + txt);
                            ErrorAlEntrar(f);
                        }
                    }
                }
                catch (Exception ex) { Trace.WriteLine("script: " + ex.Message); }
                Interlocked.Decrement(ref pendientes);
            }
        }) { IsBackground = true }.Start();
        return c;
    }
    static int pendientes;   // scripts en cola o en marcha (EncenderYa no se cuela delante de, p. ej., un apagar.ps1)
    static void Script(string nombre, string args = "") { Interlocked.Increment(ref pendientes); cola.Add("-File \"" + Path.Combine(Fase4, nombre) + "\"" + args); }

    // Hyper-V: con el VisorVM residente vivo, el cambio es un aviso (~0,1 s); si no, el script en frío (arranca VM y visor).
    [System.Runtime.InteropServices.DllImport("user32.dll")] static extern bool AllowSetForegroundWindow(int pid);
    static bool AvisarVisorVM(bool mostrar)
    {
        return Senal(mostrar ? @"Local\SurfaceDualVisorVM.Mostrar" : @"Local\SurfaceDualVisorVM.Ocultar",
                     mostrar ? @"Local\SurfaceDualVisorVM.Ocultar" : @"Local\SurfaceDualVisorVM.Mostrar", mostrar);
    }
    // Modo escritorio de Android (F7/plan/modo_escritorio_diseno.md, D8): el Visor pasa "escritorio 1|0" al agente. Sin Visor
    // nuevo (no existe el evento) no hace nada: el agente es quien confirma el modo.
    static void PedirEscritorio(bool si)
    {
        if (!Senal(si ? @"Local\SurfaceDualVisorVM.Escritorio" : @"Local\SurfaceDualVisorVM.EscritorioFuera",
                   si ? @"Local\SurfaceDualVisorVM.EscritorioFuera" : @"Local\SurfaceDualVisorVM.Escritorio")) Trace.WriteLine("el Visor no tiene modo escritorio");
    }
    static bool Senal(string evento, string contrario, bool delante = false)
    {
        EventWaitHandle e, c;
        if (!EventWaitHandle.TryOpenExisting(evento, out e)) return false;
        // La última orden gana: si la contraria sigue sin atender, se anula (si no, el Visor podría atenderlas al revés).
        if (EventWaitHandle.TryOpenExisting(contrario, out c)) using (c) c.Reset();
        if (delante) AllowSetForegroundWindow(-1);   // la Bandeja tiene la última entrada (el toque): cede al Visor el ponerse delante
        using (e) e.Set();
        return true;
    }

    // El visor apaga los gestos táctiles de 3/4 dedos de Windows con Android delante y guarda el valor original en HKCU; si
    // murió sin devolverlos, la Bandeja (arranca con la sesión) los devuelve (revisión Gemini/DeepSeek 16/11).
    [System.Runtime.InteropServices.DllImport("user32.dll")] static extern bool SystemParametersInfoW(uint a, uint u, IntPtr p, uint f);
    [System.Runtime.InteropServices.DllImport("user32.dll")] static extern bool SystemParametersInfoW(uint a, uint u, ref uint p, uint f);
    static uint LeerGestos() { uint v = 1; SystemParametersInfoW(0x2030, 0, ref v, 0); return v; }
    static void RestaurarGestos()
    {
        try
        {
            object v = Microsoft.Win32.Registry.GetValue(@"HKEY_CURRENT_USER\Software\SurfaceDual", "Gestos3y4Original", null);
            if (v == null || Process.GetProcessesByName("VisorVM").Length > 0) return;
            uint u = Convert.ToUInt32(v);
            // Mismo orden que VisorVM: valor directo y, si no lo toma, por puntero (medido 16/11: el directo funciona).
            if (!SystemParametersInfoW(0x2031, 0, (IntPtr)u, 2) || (LeerGestos() != 0) != (u != 0)) SystemParametersInfoW(0x2031, 0, ref u, 2);
            if ((LeerGestos() != 0) != (u != 0)) return;   // no se pudo: se reintenta en el próximo arranque
            using (var k = Microsoft.Win32.Registry.CurrentUser.OpenSubKey(@"Software\SurfaceDual", true)) if (k != null) k.DeleteValue("Gestos3y4Original", false);
        }
        catch (Exception ex) { Trace.WriteLine("gestos: " + ex.Message); }
    }
    static void RestaurarWindows()
    {
        // Giro bloqueado, umbral de ahorro o frecuencia virtual que dejó un visor muerto: siguen tras reiniciar y solo los
        // devuelve un visor nuevo, que puede no abrirse en días. Requiere el VisorVM.exe con "--restaurar" (un viejo abriría Android).
        const string k = @"HKEY_CURRENT_USER\Software\SurfaceDual";
        if (Process.GetProcessesByName("VisorVM").Length > 0 || (Microsoft.Win32.Registry.GetValue(k, "GiroBloqueado", 0) as int?) != 1
            && Microsoft.Win32.Registry.GetValue(k, "UmbralAhorroPlan", null) == null && !File.Exists(Path.Combine(Path.GetTempPath(), "visorvm_hz_virtual.txt"))) return;
        try { using (var p = Process.Start(new ProcessStartInfo(Path.Combine(Fase4, "host", "VisorVM.exe"), "--restaurar") { UseShellExecute = false })) p.WaitForExit(5000); }   // se espera: iniciar.ps1 lo tomaría por un visor residente
        catch (Exception ex) { Trace.WriteLine("restaurar: " + ex.Message); }
    }
    static bool VmExiste()
    {
        try
        {
            using (var s = new System.Management.ManagementObjectSearcher(@"root\virtualization\v2",
                "SELECT Name FROM Msvm_ComputerSystem WHERE ElementName='SurfaceDualAndroid'"))
            using (var c = s.Get()) return c.Count > 0;
        }
        catch { return true; }   // WMI falló: mejor intentar abrir el visor (si no hay VM, él lo avisa) que no mostrar nada
    }

    static void Entrar()
    {
        BuscarActualizacion(false);   // en segundo plano y tras el arranque (Actualizar.cs)
        if (AvisarVisorVM(true)) return;
        // En frío: primero el Visor (su pantalla de carga sale al instante, con el permiso de ponerse delante que da el
        // toque del usuario) y después encender la VM; antes el script encendía primero y no se veía nada ~10 s (16/11).
        // Sin VM (primera vez) lo hace todo iniciar.ps1: crea la VM y después abre el visor.
        if (Process.GetProcessesByName("VisorVM").Length == 0 && VmExiste())   // arrancando aún (sin eventos): no abrir otro
        {
            AllowSetForegroundWindow(-1);
            try { Process.Start(Path.Combine(Fase4, "host", "VisorVM.exe")); }
            catch (Exception ex) { Trace.WriteLine("VisorVM: " + ex.Message); }   // iniciar.ps1 lo intenta de nuevo
        }
        string desde = EncenderYa();
        Script("iniciar.ps1", desde == null ? "" : " -Desde " + desde);
    }

    // Atajo del arranque en frío (ronda 4): PowerShell tarda ~0,87 s en llegar a Start-VM; por WMI, ~20 ms. Solo cuando
    // iniciar.ps1 haría exactamente lo mismo (sin cerrojo, >= 24 GB, VM apagada con la memoria que él pondría); si no, o ante
    // cualquier error, nada: lo hace iniciar.ps1 como siempre. Devuelve la hora del encendido para iniciar.ps1 -Desde.
    [System.Runtime.InteropServices.StructLayout(System.Runtime.InteropServices.LayoutKind.Sequential)]
    class MemoriaEstado { public uint dwLength = 64, carga; public ulong total, libre, a, b, c, d, e; }
    [System.Runtime.InteropServices.DllImport("kernel32.dll")] static extern bool GlobalMemoryStatusEx([System.Runtime.InteropServices.In, System.Runtime.InteropServices.Out] MemoriaEstado m);
    static string EncenderYa()
    {
        try
        {
            if (Volatile.Read(ref pendientes) != 0) return null;
            var c = new FileInfo(Path.Combine(Fase4, "actualizando"));   // el cerrojo de iniciar.ps1, con su misma caducidad de 1 h
            if (c.Exists && c.LastWriteTime > DateTime.Now.AddHours(-1)) return null;
            var m = new MemoriaEstado();   // lo mismo que TotalPhysicalMemory de iniciar.ps1 (medido: idénticos); con menos, él congela Windows antes
            if (!GlobalMemoryStatusEx(m) || m.total / (double)(1L << 30) < 24) return null;
            object tope = Microsoft.Win32.Registry.GetValue(@"HKEY_CURRENT_USER\Software\SurfaceDual", "MemoriaVmGB", null);
            if (tope != null && !(tope is int && (int)tope > 0)) return null;   // texto, QWORD o <= 0: PowerShell los lee distinto que MemoriaAndroidGB
            using (var s = new System.Management.ManagementObjectSearcher(@"root\virtualization\v2",
                "SELECT CreationClassName, Name, EnabledState FROM Msvm_ComputerSystem WHERE ElementName='SurfaceDualAndroid'"))
            using (var vms = s.Get())
            {
                if (vms.Count != 1) return null;
                foreach (System.Management.ManagementObject vm in vms)
                {
                    if (Convert.ToUInt16(vm["EnabledState"]) != 3) return null;   // solo apagada
                    using (var q = new System.Management.ManagementObjectSearcher(@"root\virtualization\v2",
                        "SELECT VirtualQuantity FROM Msvm_MemorySettingData WHERE InstanceID LIKE 'Microsoft:" + vm["Name"] + "%'"))   // la configuración activa (las de instantáneas llevan otro GUID)
                    using (var mem = q.Get())
                    {
                        if (mem.Count != 1) return null;
                        foreach (System.Management.ManagementObject x in mem)
                            if (Convert.ToUInt64(x["VirtualQuantity"]) != (ulong)MemoriaAndroidGB * 1024) return null;   // el primer peldaño de la escalera de iniciar.ps1
                    }
                    string desde = DateTime.Now.ToString("o");
                    uint r = Convert.ToUInt32(vm.InvokeMethod("RequestStateChange", new object[] { (ushort)2, null, null }));   // 2 = encender; no se espera al trabajo
                    return r == 0 || r == 4096 ? desde : null;
                }
            }
        }
        catch (Exception ex) { Trace.WriteLine("EncenderYa: " + ex.Message); }
        return null;
    }

    static void Salir() { if (!AvisarVisorVM(false)) Script("pausar.ps1"); }
    // Preferencia del usuario, en su propio registro (HKCU, sin administrador). Por defecto activado.
    static bool Automatico
    {
        get { return ((Microsoft.Win32.Registry.GetValue(@"HKEY_CURRENT_USER\Software\SurfaceDual", "CambioAutomatico", 1) as int?) ?? 1) != 0; }   // sin la clave: activado
        set { Microsoft.Win32.Registry.SetValue(@"HKEY_CURRENT_USER\Software\SurfaceDual", "CambioAutomatico", value ? 1 : 0); }
    }

    // Postura de la Surface: Windows avisa con WM_SETTINGCHANGE "ConvertibleSlateMode" al quitar, poner o doblar el
    // teclado; SM_CONVERTIBLESLATEMODE = 0 es modo tableta. Sin sondeo.
    class Postura : NativeWindow
    {
        [System.Runtime.InteropServices.DllImport("user32.dll")] static extern int GetSystemMetrics(int i);
        [System.Runtime.InteropServices.DllImport("user32.dll")] static extern bool RegisterHotKey(IntPtr h, int id, uint mod, uint vk);
        public Postura()
        {
            CreateHandle(new CreateParams());
            // Win+Alt+A = Ir a Android (no figura en la lista de atajos de Windows 11, verificado 18/11). MOD_WIN|MOD_ALT|MOD_NOREPEAT.
            if (!RegisterHotKey(Handle, 1, 0x0008 | 0x0001 | 0x4000, 0x41)) Trace.WriteLine("Win+Alt+A ya está ocupado");
        }
        protected override void WndProc(ref Message m)
        {
            base.WndProc(ref m);
            if (m.Msg == 0x0312) { Entrar(); return; }   // WM_HOTKEY
            if (m.Msg != 0x001A || m.LParam == IntPtr.Zero) return;   // WM_SETTINGCHANGE
            if (System.Runtime.InteropServices.Marshal.PtrToStringUni(m.LParam) != "ConvertibleSlateMode") return;
            bool tableta = GetSystemMetrics(0x2003) == 0;
            Pregunta.RetirarPostura();
            if (tableta) PedirEscritorio(false);   // sin teclado no hay escritorio (regla de AOSP), aunque el cambio automático esté apagado
            if (Automatico) CambioTeclado(tableta);
        }
    }

    // ---- Android no se enciende ni se cambia de golpe (pedido del usuario 16/11). Al quitar el teclado se pregunta
    // "¿Pasar a Android?"; al ponerlo con Android delante, "¿Volver a Windows?" (volver = suspender). Así la RAM de Android
    // (12 GB fijos) no se ocupa hasta que el usuario lo enciende. Sin respuesta en 15 s gana quedarse donde está.
    enum EstadoAndroid { Apagado, Suspendido, Activo, Encendiendo }
    static EstadoAndroid Estado()
    {
        try
        {
            using (var s = new System.Management.ManagementObjectSearcher(@"root\virtualization\v2",
                "SELECT EnabledState FROM Msvm_ComputerSystem WHERE ElementName='SurfaceDualAndroid'"))
                foreach (System.Management.ManagementObject o in s.Get())
                {
                    ushort e = Convert.ToUInt16(o["EnabledState"]);   // 2 corriendo, 9 en pausa, 3 apagada, 10 encendiendo
                    return e == 2 ? EstadoAndroid.Activo : e == 9 ? EstadoAndroid.Suspendido : e == 10 ? EstadoAndroid.Encendiendo : EstadoAndroid.Apagado;
                }
        }
        catch { }
        return EstadoAndroid.Apagado;
    }
    static bool AndroidDelante()   // el VisorVM residente marca este evento mientras su ventana está a la vista
    {
        EventWaitHandle e;
        if (!EventWaitHandle.TryOpenExisting(@"Local\SurfaceDualVisorVM.Visible", out e)) return false;
        using (e) return e.WaitOne(0);
    }
    [System.Runtime.InteropServices.DllImport("user32.dll")] static extern int GetSystemMetrics(int i);
    static bool Tableta() { return GetSystemMetrics(0x2003) == 0; }   // SM_CONVERTIBLESLATEMODE: 0 = sin teclado
    static string Recordado(string clave) { return Microsoft.Win32.Registry.GetValue(@"HKEY_CURRENT_USER\Software\SurfaceDual", clave, "") as string ?? ""; }

    static void CambioTeclado(bool tableta)
    {
        if (tableta)
        {
            if (AndroidDelante()) return;
            bool apagado = Recordado("AlQuitarTeclado") == "" && Estado() == EstadoAndroid.Apagado;   // WMI (decenas de ms) solo si se va a preguntar; con "recordar" el cambio no espera
            Decidir("AlQuitarTeclado", "android", Idioma.T("Teclado quitado", "Keyboard detached"),
                apagado ? Idioma.T("¿Pasar a Android?\nAndroid está apagado: tarda unos 35 segundos en encender.", "Switch to Android?\nAndroid is off: it takes about 35 seconds to start.")
                        : Idioma.T("¿Pasar a Android?", "Switch to Android?"),
                Idioma.T("Pasar a Android", "Go to Android"), Idioma.T("Seguir en Windows", "Stay in Windows"),() => { if (Tableta()) Entrar(); });   // el teclado sigue quitado al responder
        }
        else
        {
            if (!AndroidDelante()) return;
            EventWaitHandle ev; bool escritorio = EventWaitHandle.TryOpenExisting(@"Local\SurfaceDualVisorVM.Escritorio", out ev);   // Visor sin modo escritorio: sin tercer botón
            if (escritorio) ev.Dispose();
            Decidir("AlPonerTeclado", "windows", Idioma.T("Teclado puesto", "Keyboard attached"),
                Idioma.T("¿Volver a Windows?\nAndroid queda suspendido (vuelve al instante). O siga en Android con ventanas, como en un PC.",
                         "Switch back to Windows?\nAndroid will be suspended (it resumes instantly). Or keep Android with windows, like a PC."),
                Idioma.T("Volver a Windows", "Switch to Windows"), Idioma.T("Seguir en Android", "Stay in Android"),() => { if (!Tableta()) Salir(); },
                escritorio ? "escritorio" : null, escritorio ? Idioma.T("Modo escritorio Android", "Android desktop mode") : null, () => { if (!Tableta()) PedirEscritorio(true); });
        }
    }
    // Lo recordado: 1 = la opción principal, 2 = la del medio, 0 = quedarse (o un valor que ya no existe), -1 = preguntar.
    static int Recordada(string r, string valorSi, string valorMedio)
    {
        return r == "" ? -1 : r == valorSi ? 1 : valorMedio != null && r == valorMedio ? 2 : 0;
    }
    // Si el usuario marcó "recordar", se hace sin preguntar; si no, pregunta táctil. medio: tercer botón opcional.
    static void Decidir(string clave, string valorSi, string titulo, string texto, string si, string no, Action hacer,
                        string valorMedio = null, string medio = null, Action hacerMedio = null)
    {
        int r = Recordada(Recordado(clave), valorSi, valorMedio);
        if (r == 1) hacer(); else if (r == 2) hacerMedio();
        if (r >= 0) return;
        Action<string> recordar = v => Microsoft.Win32.Registry.SetValue(@"HKEY_CURRENT_USER\Software\SurfaceDual", clave, v);
        Pregunta.Mostrar(titulo, texto, si, no, (aceptar, rec) =>
        {
            if (rec) recordar(aceptar ? valorSi : "quedarse");
            if (aceptar) hacer();
        }, medio: medio, alMedio: medio == null ? null : (Action<bool>)(rec => { if (rec) recordar(valorMedio); hacerMedio(); }));
    }

    // Diálogo táctil: botones grandes, siempre encima y sin quitar el foco (el Visor a pantalla completa sigue activo).
    // Una sola pregunta a la vez: si el teclado se quita y se pone rápido, la nueva sustituye a la vieja (que cuenta como "no").
    class Pregunta : Form
    {
        static Pregunta actual;
        Action<bool, bool> fin;
        Action<bool> alMedio;   // tercer botón (opcional): recibe "recordar"
        bool respondida;
        readonly CheckBox recordar;
        bool postura;   // pregunta del teclado (Decidir): caduca si el teclado vuelve a cambiar
        // El teclado cambió con una pregunta suya abierta: ya no vale (p. ej. "Modo escritorio" sin teclado); se cierra como "no", sin recordar.
        public static void RetirarPostura() { if (actual != null && actual.postura) { actual.recordar.Checked = false; actual.Responder(false); } }
        System.Windows.Forms.Timer limite;   // parado al responder: ni un tic más tras cerrarse (la ventana TOPMOST no sobrevive a su respuesta)
        bool teclado;   // confirmaciones del panel (Panel.cs): toman el foco y responden a Intro y Esc, como el MessageBox que sustituyen
        protected override bool ShowWithoutActivation { get { return !teclado; } }
        protected override bool ProcessCmdKey(ref Message m, Keys k) { if (teclado && (k == Keys.Enter || k == Keys.Escape)) { Responder(k == Keys.Enter); return true; } return base.ProcessCmdKey(ref m, k); }
        protected override CreateParams CreateParams { get { var p = base.CreateParams; p.ExStyle |= 0x8; return p; } }   // WS_EX_TOPMOST

        // aviso = true: sin "Recordar mi elección" y 60 s para leerlo (aviso de versión nueva).
        public static void Mostrar(string titulo, string texto, string si, string no, Action<bool, bool> fin, bool aviso = false, bool urgente = false, bool teclado = false,
                                   string medio = null, Action<bool> alMedio = null)
        {
            if (aviso && !urgente && actual != null) return;   // no tapa una pregunta del teclado: el aviso vuelve en la próxima sesión
            if (actual != null) { actual.recordar.Checked = false; actual.Responder(false); }   // sustituida: no cuenta como respuesta ni se recuerda
            actual = new Pregunta(titulo, texto, si, no, fin, aviso, medio) { teclado = teclado, alMedio = alMedio, postura = !aviso && !teclado };
            actual.Show();
        }

        // Aspecto del ContentDialog de Windows 11 (pedido del usuario 16/11: el anterior era grande y borroso): proceso con
        // conciencia de DPI (Main), medidas en píxeles lógicos × escala, tema claro/oscuro del usuario, esquinas redondeadas
        // de DWM y botón principal con el color de acento.
        [System.Runtime.InteropServices.DllImport("dwmapi.dll")] static extern int DwmSetWindowAttribute(IntPtr h, int a, ref int v, int t);
        [System.Runtime.InteropServices.DllImport("dwmapi.dll")] static extern int DwmGetColorizationColor(out uint c, out bool opaco);

        Pregunta(string titulo, string texto, string si, string no, Action<bool, bool> fin, bool aviso, string medio)
        {
            this.fin = fin;
            var pantalla = Screen.PrimaryScreen.Bounds;
            float e = EscalaEn(new Point(pantalla.X + pantalla.Width / 2, pantalla.Y + pantalla.Height / 2), 2f);   // escala de la pantalla donde sale (p. ej. 2 en la Surface)
            Func<float, int> px = v => (int)Math.Round(v * e);
            bool claro = ((Microsoft.Win32.Registry.GetValue(@"HKEY_CURRENT_USER\Software\Microsoft\Windows\CurrentVersion\Themes\Personalize",
                                                              "AppsUseLightTheme", 1) as int?) ?? 1) != 0;
            Color fondo = claro ? Color.White : Color.FromArgb(0x2B, 0x2B, 0x2B), pie = claro ? Color.FromArgb(0xF3, 0xF3, 0xF3) : Color.FromArgb(0x20, 0x20, 0x20);
            Color tinta = claro ? Color.FromArgb(0x1A, 0x1A, 0x1A) : Color.White, tenue = claro ? Color.FromArgb(0x5F, 0x5F, 0x5F) : Color.FromArgb(0xC5, 0xC5, 0xC5);
            uint c; bool op; Color acento = DwmGetColorizationColor(out c, out op) == 0 ? Color.FromArgb(255, Color.FromArgb((int)c)) : Color.FromArgb(0x00, 0x5F, 0xB8);

            int ancho = px(medio == null ? 480 : 640), margen = px(24), altoPie = px(80), altoBoton = px(40);
            string[] lineas = texto.Split(new[] { '\n' }, 2);   // título y, debajo, el resto (puede tener varias líneas)
            var fTitulo = new Font("Segoe UI Variable Display Semibold", 20f * e, GraphicsUnit.Pixel);
            var fTexto = new Font("Segoe UI Variable Text", 14f * e, GraphicsUnit.Pixel);
            var cuerpo = lineas.Length > 1 ? lineas[1] : "";
            int altoCuerpo = cuerpo == "" ? 0 : TextRenderer.MeasureText(cuerpo, fTexto, new Size(ancho - 2 * margen, 0), TextFormatFlags.WordBreak).Height;
            int alto = margen + px(28) + px(8) + altoCuerpo + px(16) + (aviso ? 0 : px(24)) + margen + altoPie;

            Text = titulo; FormBorderStyle = FormBorderStyle.None; StartPosition = FormStartPosition.Manual; ShowInTaskbar = false;
            Bounds = new Rectangle(pantalla.X + (pantalla.Width - ancho) / 2, pantalla.Y + (pantalla.Height - alto) / 2, ancho, alto);
            BackColor = fondo; ForeColor = tinta;
            int y = margen;
            Controls.Add(new Label { Text = lineas[0], Font = fTitulo, ForeColor = tinta, AutoSize = false, Bounds = new Rectangle(margen, y, ancho - 2 * margen, px(28)) });
            y += px(36);
            if (cuerpo != "") { Controls.Add(new Label { Text = cuerpo, Font = fTexto, ForeColor = tenue, Bounds = new Rectangle(margen, y, ancho - 2 * margen, altoCuerpo) }); y += altoCuerpo + px(16); }
            recordar = new CheckBox { Visible = !aviso, Text = Idioma.T("Recordar mi elección", "Remember my choice"), Font = fTexto, ForeColor = tinta, Bounds = new Rectangle(margen, y, ancho - 2 * margen, px(24)) };
            Controls.Add(recordar);
            var zonaPie = new Panel { BackColor = pie, Bounds = new Rectangle(0, alto - altoPie, ancho, altoPie) };
            int botones = no == null ? 1 : medio == null ? 2 : 3;   // no == null: aviso con un solo boton
            int anchoBoton = (ancho - 2 * margen - (botones - 1) * px(8)) / botones, yb = (altoPie - altoBoton) / 2;
            Func<string, Boton> secundario = t => new Boton(t, claro ? Color.FromArgb(0xFB, 0xFB, 0xFB) : Color.FromArgb(0x37, 0x37, 0x37), tinta, px(4), fTexto,
                                                            claro ? Color.FromArgb(0xE5, 0xE5, 0xE5) : Color.FromArgb(0x45, 0x45, 0x45));
            var bSi = new Boton(si, acento, Color.White, px(4), fTexto) { Bounds = new Rectangle(margen, yb, anchoBoton, altoBoton) };
            var bNo = secundario(no ?? ""); bNo.Bounds = new Rectangle(margen + (botones - 1) * (anchoBoton + px(8)), yb, anchoBoton, altoBoton);
            bSi.Click += (s, ev) => Responder(true);
            bNo.Click += (s, ev) => Responder(false);
            zonaPie.Controls.Add(bSi);
            if (botones == 3)   // antes que "no": el orden del tabulador y del Narrador es el que se ve
            {
                var bMedio = secundario(medio); bMedio.Bounds = new Rectangle(margen + anchoBoton + px(8), yb, anchoBoton, altoBoton);
                bMedio.Click += (s, ev) => Responder(false, true);
                zonaPie.Controls.Add(bMedio);
            }
            if (no != null) zonaPie.Controls.Add(bNo);
            Controls.Add(zonaPie);
            // Cuenta atrás visible en el botón "no" (la pregunta del teclado se cierra sola a los 15 s y no se veía cuándo).
            int resto = aviso ? 60 : 15;
            if (!aviso) bNo.Text = no + " (" + resto + ")";
            limite = new System.Windows.Forms.Timer { Interval = 1000 };
            limite.Tick += (s, e) =>
            {
                if (--resto > 0) { if (!aviso) { bNo.Text = no + " (" + resto + ")"; bNo.Invalidate(); } return; }
                limite.Stop(); recordar.Checked = false; Responder(false);   // sin respuesta: se queda y no se recuerda
            };
            limite.Start();
        }

        protected override void OnHandleCreated(EventArgs ev)
        {
            base.OnHandleCreated(ev);
            int redondo = 2; DwmSetWindowAttribute(Handle, 33, ref redondo, 4);   // DWMWA_WINDOW_CORNER_PREFERENCE = redondeado
        }

        // Botón plano redondeado como los de Windows 11 (los de WinForms se ven de Windows 7).
        sealed class Boton : Control
        {
            readonly Color relleno, borde; readonly int radio; bool encima, pulsado;
            public Boton(string texto, Color relleno, Color tinta, int radio, Font letra, Color? borde = null)
            {
                Text = texto; this.relleno = relleno; ForeColor = tinta; this.radio = radio; Font = letra; this.borde = borde ?? relleno;
                SetStyle(ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.UserPaint | ControlStyles.SupportsTransparentBackColor, true);
                Cursor = Cursors.Hand;
            }
            protected override void OnMouseEnter(EventArgs e) { encima = true; Invalidate(); base.OnMouseEnter(e); }
            protected override void OnMouseLeave(EventArgs e) { encima = pulsado = false; Invalidate(); base.OnMouseLeave(e); }
            protected override void OnMouseDown(MouseEventArgs e) { pulsado = true; Invalidate(); base.OnMouseDown(e); }
            protected override void OnMouseUp(MouseEventArgs e) { pulsado = false; Invalidate(); base.OnMouseUp(e); }
            protected override void OnPaint(PaintEventArgs e)
            {
                var g = e.Graphics; g.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
                g.Clear(Parent != null ? Parent.BackColor : BackColor);
                var c = pulsado ? ControlPaint.Dark(relleno, 0.1f) : encima ? ControlPaint.Light(relleno, 0.15f) : relleno;
                var r = new Rectangle(0, 0, Width - 1, Height - 1); int d = radio * 2;
                using (var p = new System.Drawing.Drawing2D.GraphicsPath())
                {
                    p.AddArc(r.X, r.Y, d, d, 180, 90); p.AddArc(r.Right - d, r.Y, d, d, 270, 90);
                    p.AddArc(r.Right - d, r.Bottom - d, d, d, 0, 90); p.AddArc(r.X, r.Bottom - d, d, d, 90, 90); p.CloseFigure();
                    using (var b = new SolidBrush(c)) g.FillPath(b, p);
                    using (var l = new Pen(borde)) g.DrawPath(l, p);
                }
                TextRenderer.DrawText(g, Text, Font, ClientRectangle, ForeColor, TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter);
            }
        }

        void Responder(bool aceptar, bool medio = false)
        {
            if (respondida) return;
            respondida = true; if (limite != null) { limite.Stop(); limite.Dispose(); }
            if (actual == this) actual = null;
            bool r = recordar.Checked;
            Close();
            if (medio) alMedio(r); else fin(aceptar, r);
        }
    }

    // Aviso con el mismo estilo que las preguntas (un botón; con "detalle", un segundo "Ver detalles" que abre ese archivo).
    // texto: título, salto de línea y explicación sin jerga. Desde cualquier hilo.
    static void Avisar(string texto, string detalle = null)
    {
        EnUi(() => Pregunta.Mostrar("Surface Dual", texto, detalle != null ? Idioma.T("Ver detalles", "See details") : Idioma.T("Entendido", "OK"),
            detalle != null ? Idioma.T("Cerrar", "Close") : null,
            (si, _) => { if (si && detalle != null) try { Process.Start("notepad.exe", "\"" + detalle + "\""); } catch (Exception) { } }, true, true));
    }
    static void ErrorAlEntrar(string archivo)
    {
        Avisar(Idioma.T("No se pudo pasar a Android\nAndroid no arrancó y Windows sigue como estaba. Cierre programas pesados y vuelva a intentarlo; si sigue igual, pulse «Ver detalles» y envíenos ese archivo.",
            "Could not switch to Android\nAndroid did not start and Windows is as it was. Close heavy programs and try again; if it keeps happening, press \"See details\" and send us that file."), archivo);
    }

    static void Apagar() { Script("apagar.ps1"); }   // apagado ordenado; libera su memoria
    // Ícono propio dibujado al vuelo (verde Android, "A"), sin archivos extra.
    static Icon Icono()
    {
        var b = new Bitmap(32, 32);
        using (var g = Graphics.FromImage(b))
        {
            g.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
            g.FillEllipse(new SolidBrush(Color.FromArgb(0x3D, 0xDC, 0x84)), 1, 1, 30, 30);
            using (var f = new Font("Segoe UI Variable Text Semibold", 15, GraphicsUnit.Pixel))
                g.DrawString("A", f, Brushes.Black, new RectangleF(0, 0, 32, 32), new StringFormat { Alignment = StringAlignment.Center, LineAlignment = StringAlignment.Center });
        }
        return Icon.FromHandle(b.GetHicon());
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
