// Trackpad con Android delante (F7/plan/scroll_trackpad.md): todo es de Android, como Windows hace con sus programas. Tres dedos: arriba = Recientes,
// abajo = inicio, a los lados = selector de apps (la tira la dibuja el launcher; se elige al levantar), toque = ventana de apps. Cuatro y cinco dedos: se toman y no hacen nada (ningún
// gesto lleva a Windows; el paso a Windows es Win+Tab). Dos dedos: rueda de Windows (VisorVM.Rueda), sin pasar por aquí.
// API oficial TouchpadGesturesController (Windows 11 24H2, learn.microsoft.com/windows/win32/input-precisiontouchpad): la app que está delante recibe
// los gestos globales en vez del sistema, sin tocar Configuración; en segundo plano, o si el visor muere, Windows vuelve a tenerlos todos.
// SURFACEDUAL_TRACKPAD=0 lo apaga.
using System;
using System.Collections.Generic;
using System.Runtime.CompilerServices;
using System.Runtime.InteropServices;
using System.Threading;
using System.Windows.Forms;
using Windows.UI.Core;
using Windows.UI.Input;

sealed class GestoTrackpad
{
    [StructLayout(LayoutKind.Sequential)] struct Punto { public int X, Y; }
    [StructLayout(LayoutKind.Sequential)] struct PointerInfo
    {
        public uint tipo, id, frameId, flags; public IntPtr dispositivo, destino;
        public Punto pixel, himetric, pixelRaw, himetricRaw;
        public uint tiempo, historial; public int datos; public uint teclas; public ulong rendimiento; public uint cambioBoton;
    }
    [DllImport("user32.dll")] static extern bool GetPointerInfo(uint id, out PointerInfo info);

    const int Umbral = 600;   // himetric: 6 mm de recorrido medio deciden la dirección
    // Selector: una app cada 12 mm a los lados (~6 apps en un barrido del panel de la Surface), con 2,5 mm de margen para que no tiemble entre dos.
    // shortcut: calibrado sin dedos reales (Windows 11 no publica el suyo), ajustar Paso tras probarlo con la mano.
    const int Paso = 1200, Margen = 250;
    sealed class Dedo { public uint id; public Punto ini, fin; public bool puesto; public int visto; }
    readonly Action<string> orden;   // "recientes", "inicio", "apps" o "selector <fase>,<pasos>"
    readonly Dictionary<uint, Dedo> dedos = new Dictionary<uint, Dedo>();   // como todo lo de abajo salvo activo: solo el hilo propio
    TouchpadGesturesController control;
    System.Windows.Forms.Timer vigia;   // con la tira abierta: si se perdió el "arriba" de los dedos, se cierra igual (hilo propio)
    readonly object cerrojo = new object();   // abrir, mover y cerrar la tira: Activar llega del hilo de la ventana
    int decidido, perdidos;
    volatile int pasos, selector;   // selector 1 = la tira está abierta en el launcher
    volatile bool activo, limpiar;

    public GestoTrackpad(Action<string> orden, bool real = true)
    {
        this.orden = orden;
        if (!real || Environment.GetEnvironmentVariable("SURFACEDUAL_TRACKPAD") == "0") return;
        // Hilo propio con mensajes: el controlador crea ahí su ventana y da ahí sus eventos; la ventana del visor sigue recibiendo la rueda como siempre.
        var h = new Thread(() =>
        {
            try { if (Crear()) Application.Run(); } catch (Exception e) { System.Diagnostics.Trace.WriteLine("trackpad: " + e.Message); }   // Windows sin la API: sus gestos, como antes
        }) { IsBackground = true, Name = "trackpad" };
        h.SetApartmentState(ApartmentState.STA); h.Start();
    }

    [MethodImpl(MethodImplOptions.NoInlining)]
    bool Crear()
    {
        if (!TouchpadGesturesController.IsSupported()) return false;
        var c = TouchpadGesturesController.CreateForProcess();
        c.SupportedGestures = TouchpadGlobalGestureKinds.ThreeFingerManipulations | TouchpadGlobalGestureKinds.ThreeFingerActions
            | TouchpadGlobalGestureKinds.FourFingerManipulations | TouchpadGlobalGestureKinds.FourFingerActions
            | TouchpadGlobalGestureKinds.FiveFingerManipulations | TouchpadGlobalGestureKinds.FiveFingerActions;
        c.GlobalActionPerformed += (s, e) => { if (e.Action == TouchpadGlobalAction.ThreeFingerTap) orden("apps"); };   // los demás toques y pulsaciones: nada
        c.PointerPressed += (s, e) => Pulsado(e);
        c.PointerMoved += (s, e) => Movido(e);
        c.PointerReleased += (s, e) => Soltado(e);
        vigia = new System.Windows.Forms.Timer { Interval = 500 };
        vigia.Tick += (s, e) => Vigilar();
        control = c; Aplicar();
        return true;
    }

    public void Activar(bool si)
    {
        lock (cerrojo) activo = si;   // antes de cerrar: Movido ya no abre otra con la ventana yéndose
        Cerrar("cancelar");   // sin los dedos (otra ventana delante, Android oculto) la tira no se queda abierta
        if (si) limpiar = true;
        if (control != null) Aplicar();
    }
    [MethodImpl(MethodImplOptions.NoInlining)]
    void Aplicar() { try { control.Enabled = activo; } catch (Exception e) { System.Diagnostics.Trace.WriteLine("trackpad: " + e.Message); } }

    // 0 = aún no se sabe, 1 = arriba, 2 = derecha, 3 = abajo, 4 = izquierda. En himetric; y crece hacia el usuario.
    static int Direccion(int dx, int dy)
    {
        if (Math.Max(Math.Abs(dx), Math.Abs(dy)) < Umbral) return 0;
        return -dy > Math.Abs(dx) ? 1 : dy > Math.Abs(dx) ? 3 : dx > 0 ? 2 : 4;
    }
    static readonly string[] Ordenes = { null, "recientes", null, "inicio", null };   // 2 y 4 (lados): el selector
    // Pasos del selector con margen: cambia cuando el recorrido pasa medio paso más el margen del centro del paso actual. Dedos a la derecha = positivo.
    internal static int Pasos(int actual, int dx)
    {
        while (actual < 99 && dx >= actual * Paso + Paso / 2 + Margen) actual++;
        while (actual > -99 && dx <= actual * Paso - Paso / 2 - Margen) actual--;
        return actual;
    }
    // Una vez por apertura, de cualquier hilo; con el cerrojo, ningún "mover" sale después de cerrar.
    void Cerrar(string fase) { lock (cerrojo) if (selector == 1) { selector = 0; orden("selector " + fase + "," + pasos); } }
    // Dedos quietos pero puestos no cierran: visto hace < 1 s o en contacto, y dos vueltas seguidas sin ninguno (como Pulsado).
    void Vigilar()
    {
        PointerInfo q; bool puestos = false; int ahora = Environment.TickCount;
        if (selector == 0) { vigia.Stop(); return; }
        foreach (var d in dedos.Values) puestos |= d.puesto && (unchecked(ahora - d.visto) < 1000 || GetPointerInfo(d.id, out q) && (q.flags & 4) != 0);   // POINTER_FLAG_INCONTACT
        if (puestos) { perdidos = 0; return; }
        if (++perdidos < 2) return;
        vigia.Stop(); Cerrar(Final()); dedos.Clear(); decidido = 0;
    }
    bool Abrir() { lock (cerrojo) { if (!activo) return false; pasos = 0; perdidos = 0; selector = 1; orden("selector empezar,0"); return true; } }   // con la ventana delante
    string Final() { return pasos == 0 ? "cancelar" : "soltar"; }   // de vuelta en la app de partida, nada (lo que marca la tira)

    void Pulsado(PointerEventArgs e)
    {
        PointerInfo p; uint id = e.CurrentPoint.PointerId;
        if (!GetPointerInfo(id, out p)) return;
        int ahora = Environment.TickCount; bool alguno = false;
        PointerInfo q;   // su "arriba" se pudo perder al cambiar de ventana: no estorba al gesto siguiente; quieto pero puesto, sí cuenta
        foreach (var d in dedos.Values) alguno |= d.puesto && (unchecked(ahora - d.visto) < 1000 || GetPointerInfo(d.id, out q) && (q.flags & 4) != 0);   // POINTER_FLAG_INCONTACT
        if (limpiar) { limpiar = false; alguno = false; }   // la ventana volvió a primer plano: lo de antes ya no cuenta
        // Gesto nuevo con la tira abierta (se perdió el "arriba") o un cuarto dedo: no se elige nada.
        // shortcut: si se pierde el "arriba" de los tres dedos, la tira sigue abierta hasta el siguiente toque del panel o cambiar de ventana; si pasa, un tope de tiempo.
        Cerrar("cancelar");
        if (!alguno) { dedos.Clear(); decidido = 0; }
        foreach (var d in dedos.Values) d.ini = d.fin;   // el recorrido cuenta desde que están todos: lo de antes del último dedo no es el gesto
        dedos[id] = new Dedo { id = id, ini = p.himetric, fin = p.himetric, puesto = true, visto = ahora };
    }
    void Movido(PointerEventArgs e)
    {
        PointerInfo p; Dedo d; uint id = e.CurrentPoint.PointerId;
        if (limpiar) { limpiar = false; dedos.Clear(); decidido = 0; }   // volvió a primer plano con dedos puestos: ese gesto ya no cuenta
        if (!dedos.TryGetValue(id, out d) || !GetPointerInfo(id, out p)) return;
        d.fin = p.himetric; d.visto = Environment.TickCount;
        if (decidido != 0 && selector == 0 || dedos.Count != 3) return;   // cuatro o cinco dedos: nada
        int dx = 0, dy = 0;
        foreach (var x in dedos.Values) { if (!x.puesto) return; dx += x.fin.X - x.ini.X; dy += x.fin.Y - x.ini.Y; }
        dx /= 3; dy /= 3;
        if (decidido == 0)
        {
            decidido = Direccion(dx, dy);
            if (decidido == 1 || decidido == 3) { orden(Ordenes[decidido]); return; }   // una vez por gesto
            if (decidido == 0) return;
            if (!Abrir()) return;
            if (vigia != null) vigia.Start();
        }
        int n = Pasos(pasos, dx);
        if (n != pasos) lock (cerrojo) if (selector == 1) { pasos = n; orden("selector mover," + n); }
    }
    void Soltado(PointerEventArgs e)
    {
        Dedo d;
        if (!dedos.TryGetValue(e.CurrentPoint.PointerId, out d)) return;
        d.puesto = false;
        Cerrar(Final());   // al levantar el primero, como Windows
        foreach (var x in dedos.Values) if (x.puesto) return;
        dedos.Clear(); decidido = 0;
    }

    internal static int Autoprueba()
    {
        bool ok = Direccion(0, -599) == 0 && Direccion(0, -600) == 1 && Direccion(300, -700) == 1 && Direccion(0, 700) == 3 && Direccion(300, 700) == 3
            && Direccion(700, -600) == 2 && Direccion(-700, 0) == 4 && Direccion(700, 700) == 2 && Direccion(-700, -700) == 4
            && Ordenes[Direccion(0, -900)] == "recientes" && Ordenes[Direccion(0, 900)] == "inicio" && Ordenes[Direccion(900, 0)] == null && Ordenes[Direccion(-900, 0)] == null
            // selector: el primer paso a 8,5 mm, luego cada 12; con margen no tiembla; vuelve atrás y pasa a negativo
            && Pasos(0, 600) == 0 && Pasos(0, 849) == 0 && Pasos(0, 850) == 1 && Pasos(1, 1000) == 1 && Pasos(1, 950) == 1 && Pasos(1, 349) == 0
            && Pasos(1, 351) == 1 && Pasos(0, 4000) == 3 && Pasos(3, 0) == 0 && Pasos(0, -850) == -1 && Pasos(0, 2000000) == 99 && Pasos(5, -2000000) == -99
            && Selector()
            && Marshal.SizeOf(typeof(PointerInfo)) == 96;
        Console.WriteLine(ok ? "trackpad OK" : "trackpad FALLA"); return ok ? 0 : 1;
    }
    // La secuencia de órdenes del selector sin dedos: abrir, mover, cerrar una sola vez (también desde Activar), cancelar si vuelve al origen.
    static bool Selector()
    {
        var o = new List<string>(); var g = new GestoTrackpad(o.Add, false);   // sin hilo ni controlador: vigia queda en null
        g.selector = 1; g.pasos = 2; g.Cerrar("soltar"); g.Cerrar("cancelar"); g.Activar(false);
        g.selector = 1; g.pasos = 0; g.Activar(false);
        bool sinVentana = !g.Abrir();   // ya sin la ventana delante no se abre otra
        g.Activar(true); g.Abrir(); g.pasos = 1; g.Cerrar(g.Final()); g.Abrir(); g.Cerrar(g.Final());
        return sinVentana && string.Join("|", o) == "selector soltar,2|selector cancelar,0|selector empezar,0|selector soltar,1|selector empezar,0|selector cancelar,0";
    }
}
