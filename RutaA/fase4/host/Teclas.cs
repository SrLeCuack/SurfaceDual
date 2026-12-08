// Quién se lleva cada tecla con Android delante (F7/plan/scroll_trackpad.md). Solo decide: el gancho (VisorVM.Teclado) ejecuta. No guarda qué se
// escribe: únicamente las teclas que ahora mismo están pulsadas en Android, para soltarlas donde se pulsaron.
//  - Win pasa siempre a Windows (pulsar y soltar): nunca queda pegada aunque el visor se cierre, y Win+L, Win+D, Win+Tab... son los de Windows.
//  - Win sola (sin otra tecla entre medias) = inicio de Android; la máscara evita que Windows abra su menú Inicio.
//  - Win+Tab = volver a Windows (el Visor se oculta; con Windows delante, el gancho de vuelta del Visor lo trae). WinTab=false: la Vista de tareas de siempre.
//  - Copilot = Win+Mayús+F23 (F23 = VK 0x86): F23 no llega a Windows y abre Gemini en Android.
//  - Captura (la tecla de captura que comparte sitio con F8, sin Fn): Impr Pant va a Android como KEY_SYSRQ (VisorVM.Linux) y Win+Mayús+S se queda aquí
//    y hace la captura de Android, no la Herramienta Recortes. F8 (con Fn) sigue siendo F8 de Android.
//  - Modo escritorio de Android (línea "escritorio 1" del agente; F7/plan/modo_escritorio_diseno.md): Win+←/→/↑/↓ y Win+D son órdenes de ventana
//    (el agente decide con el estado de la ventana), Win+Z = panel de diseños (Snap Layouts), Alt+F4 cierra la ventana enfocada y Alt+Tab (Mayús = hacia atrás, Esc = cancelar) es el selector
//    de apps del launcher. Fuera del modo, nada de esto cambia.
//  - Todo lo demás, a Android. Una tecla se suelta donde se pulsó: si Windows la vio bajar, Windows la ve subir.
using System;
using System.Collections.Generic;

sealed class TeclasVisor
{
    [Flags] internal enum Que { Android = 0, Windows = 1, Inicio = 2, Gemini = 4, Mascara = 8, Nada = 16, AWindows = 32, Captura = 64, Ventana = 128, Selector = 256 }
    const uint LWin = 0x5B, RWin = 0x5C, F23 = 0x86, Tab = 0x09, S = 0x53, F4 = 0x73, Esc = 0x1B;
    // HKCU\Software\SurfaceDual\WinTab = 0 (casilla de la Bandeja): Win+Tab es la Vista de tareas. En memoria: los ganchos no leen el registro
    // (Windows quita un gancho lento); el Visor lo relee cuando la Bandeja avisa (evento Local\SurfaceDualVisorVM.WinTab). Vale sin reiniciar el Visor.
    internal static volatile bool WinTab = true;   // el Visor lo carga del registro antes de crear su ventana y sus ganchos (Main)
    internal static bool LeerWinTab() { return ((Microsoft.Win32.Registry.GetValue(@"HKEY_CURRENT_USER\Software\SurfaceDual", "WinTab", 1) as int?) ?? 1) != 0; }
    bool tabWin;   // el Tab de un Win+Tab: su repetición y su "arriba" no son de nadie
    // Pasa entre este gancho y el de vuelta del Visor al cambiar de lado. Al leerlo cuenta también el Tab retenido por el selector Alt+Tab (scancode 0x0F, o Tab << 20 si llegó sin scancode):
    // Windows no lo vio bajar, así que su repetición y su "arriba" se tragan allí.
    internal bool TabPulsado { get { return tabWin || tragadas.Contains(0x0F) || tragadas.Contains(Tab << 20); } set { tabWin = value; } }
    struct Pulsada { public uint vk; public int codigo; }
    readonly Dictionary<uint, Pulsada> enAndroid = new Dictionary<uint, Pulsada>();   // tecla física -> con qué VK bajó y su código de Linux
    int wins;   // 1 = izquierda, 2 = derecha
    bool otra, modificador, copilot, recorte;   // desde que bajó Win: hubo otra tecla; había un modificador puesto
    internal bool Escritorio;   // modo escritorio de Android, según el agente
    internal string Orden;      // con Ventana: izq|der|max|abajo|escritorio|disenos|cerrar; con Selector: mover,N|soltar,N|cancelar,N
    readonly HashSet<uint> tragadas = new HashSet<uint>();   // teclas físicas hechas orden: su repetición y su "arriba" no son de nadie
    int altTab;   // pasos del selector abierto con Alt+Tab (+1 por Tab, -1 con Mayús)
    bool altTabAbierto;
    internal readonly List<KeyValuePair<uint, int>> Devueltas = new List<KeyValuePair<uint, int>>();   // modificadores (VK, código) que pasan de Android a Windows en este paso

    // id = tecla física. yaAbajo, winFisica y mayusFisica: lo que Windows cree pulsado ANTES de esta tecla (GetAsyncKeyState dentro del gancho; lo que se traga el gancho no cuenta).
    internal Que Paso(uint vk, uint id, bool abajo, ref int codigo, bool yaAbajo, bool winFisica, bool mayusFisica)
    {
        Devueltas.Clear(); Orden = null;
        if (!winFisica) wins = 0;   // su "arriba" no llegó aquí (bloqueo, escritorio seguro)
        if (vk == LWin || vk == RWin)
        {
            int bit = vk == LWin ? 1 : 2;
            if (abajo)
            {
                if (yaAbajo) return Que.Windows;   // repetición
                Que sel = Que.Windows;
                if (altTabAbierto) { altTabAbierto = false; Orden = "cancelar," + altTab; altTab = 0; sel |= Que.Selector; }   // Win se lleva Alt a Windows: su "arriba" ya no cerraría la tira
                otra = wins != 0; modificador = false;   // la segunda Win a la vez ya es combinación
                wins |= bit;
                foreach (var t in enAndroid) if (t.Value.vk >= 0xA0 && t.Value.vk <= 0xA5) Devueltas.Add(new KeyValuePair<uint, int>(t.Value.vk, t.Value.codigo));   // Mayús, Ctrl y Alt
                if (Devueltas.Count > 0) { modificador = true; foreach (var i in new List<uint>(enAndroid.Keys)) if (enAndroid[i].vk >= 0xA0 && enAndroid[i].vk <= 0xA5) enAndroid.Remove(i); }
                return sel;
            }
            if ((wins & bit) == 0) return Que.Windows;
            wins &= ~bit;
            if (otra || wins != 0) return Que.Windows;
            return modificador ? Que.Windows | Que.Mascara : Que.Windows | Que.Inicio | Que.Mascara;
        }
        if (!abajo)
        {
            if (vk == Tab && tabWin) { tabWin = false; return Que.Nada; }
            if (tragadas.Remove(id)) return Que.Nada;
            Pulsada k;
            if (enAndroid.TryGetValue(id, out k))
            {
                codigo = k.codigo; enAndroid.Remove(id);
                if (!altTabAbierto || !EsAlt(k.vk) || Con(0xA4, 0xA5)) return Que.Android;
                altTabAbierto = false; Orden = "soltar," + altTab; altTab = 0;   // soltar Alt abre la marcada (el agente pone el "empezar" si falta)
                return Que.Android | Que.Selector;
            }
            if (vk == F23 && copilot) { copilot = false; return Que.Nada; }
            if (vk == S && recorte) { recorte = false; return Que.Nada; }
            return Que.Windows;
        }
        if (enAndroid.TryGetValue(id, out Pulsada r)) { codigo = r.codigo; return Que.Android; }   // repetición
        if (tragadas.Contains(id) && !(vk == Tab && altTabAbierto && Escritorio)) return Que.Nada;   // sin el modo (agente caído) tampoco va a Android: su "arriba" ya no llegaría   // repetición de una orden (la de Tab sí avanza, como en Windows)
        if (vk == F23 && (wins != 0 && mayusFisica || copilot))
        {
            bool nueva = !copilot;
            copilot = otra = true;
            return nueva ? Que.Nada | Que.Gemini | Que.Mascara : Que.Nada;
        }
        if (vk == S && (wins != 0 && mayusFisica && !yaAbajo || recorte))   // Win+Mayús+S: captura de Android (una vez; repetición y "arriba", tragados)
        {
            bool nueva = !recorte;
            recorte = otra = true;
            return nueva ? Que.Nada | Que.Captura | Que.Mascara : Que.Nada;
        }
        if (vk == Tab && (wins != 0 && !yaAbajo && WinTab || tabWin))
        {
            bool nueva = !tabWin;
            tabWin = otra = true;
            return nueva ? Que.Nada | Que.Mascara | Que.AWindows : Que.Nada;
        }
        if (Escritorio && !yaAbajo)
        {
            string o = wins == 0 ? null : vk == 0x25 ? "izq" : vk == 0x27 ? "der" : vk == 0x26 ? "max" : vk == 0x28 ? "abajo" : vk == 0x44 ? "escritorio" : vk == 0x5A ? "disenos" : null;
            if (o != null) { otra = true; tragadas.Add(id); Orden = o; return Que.Nada | Que.Ventana | Que.Mascara; }   // la máscara: soltar Win no abre Inicio
            if (wins == 0 && vk == F4 && Con(0xA4, 0xA5)) { tragadas.Add(id); Orden = "cerrar"; return Que.Nada | Que.Ventana; }
            if (wins == 0 && vk == Tab && Con(0xA4, 0xA5))
            {
                tragadas.Add(id); altTabAbierto = true; altTab += Con(0xA0, 0xA1) ? -1 : 1; altTab = Math.Max(-99, Math.Min(99, altTab));   // el agente acepta dos cifras
                Orden = "mover," + altTab; return Que.Nada | Que.Selector;
            }
        }
        if (altTabAbierto && vk == Esc) { tragadas.Add(id); altTabAbierto = false; Orden = "cancelar," + altTab; altTab = 0; return Que.Nada | Que.Selector; }
        if (yaAbajo) return Que.Windows;   // repetición de una tecla que Windows vio bajar
        if (wins != 0) { otra = true; return Que.Windows; }
        enAndroid[id] = new Pulsada { vk = vk, codigo = codigo };
        return Que.Android;
    }

    static bool EsAlt(uint vk) { return vk == 0xA4 || vk == 0xA5; }
    bool Con(uint a, uint b) { foreach (var t in enAndroid.Values) if (t.vk == a || t.vk == b) return true; return false; }   // modificador puesto en Android
    internal bool Tiene(int codigo) { foreach (var t in enAndroid.Values) if (t.codigo == codigo) return true; return false; }   // en el teclado
    internal void Entrar(bool izquierda, bool derecha) { wins = (izquierda ? 1 : 0) | (derecha ? 2 : 0); otra = true; }   // Win ya pulsada al llegar el foco: sus combinaciones son de Windows y soltarla no es "sola"
    // El visor perdió el foco. true = había un selector de Alt+Tab abierto: quien llama lo cancela.
    internal bool Olvidar() { bool sel = altTabAbierto; enAndroid.Clear(); tragadas.Clear(); wins = altTab = 0; otra = modificador = copilot = tabWin = recorte = altTabAbierto = false; return sel; }

    internal static int Autoprueba()
    {
        bool ok = true; int k = 0, n = 0;
        Func<TeclasVisor, uint, bool, bool, bool, Que> p = (t, vk, abajo, ya, w) => { k = (int)vk; return t.Paso(vk, vk, abajo, ref k, ya, w, w); };
        Action<Que, Que> es = (a, b) => { n++; if (a != b) { ok = false; Console.WriteLine("teclas: paso " + n + " da " + a + ", se esperaba " + b); } };
        const Que W = Que.Windows, A = Que.Android, Ini = Que.Windows | Que.Inicio | Que.Mascara, Gem = Que.Nada | Que.Gemini | Que.Mascara;
        var v = new TeclasVisor(); WinTab = true;   // la autoprueba no depende del ajuste de este equipo
        es(p(v, LWin, true, false, false), W); es(p(v, LWin, false, true, true), Ini);                                                     // sola
        es(p(v, RWin, true, false, false), W); es(p(v, RWin, false, true, true), Ini);                                                     // la derecha también
        es(p(v, LWin, true, false, false), W); es(p(v, LWin, true, true, true), W); es(p(v, LWin, false, true, true), Ini);                // mantenida (repetición)
        es(p(v, LWin, true, false, false), W); es(p(v, RWin, true, false, true), W); es(p(v, LWin, false, true, true), W);                 // las dos a la vez: no es sola...
        es(p(v, 0x45, true, false, true), W); es(p(v, 0x45, false, true, true), W); es(p(v, RWin, false, true, true), W);                  // ...y con una aún puesta, E es de Windows
        es(p(v, LWin, true, false, false), W); es(p(v, 0x44, true, false, true), W); es(p(v, 0x44, true, true, true), W);                  // Win+D con repetición
        es(p(v, LWin, false, true, true), W); es(p(v, 0x44, true, true, false), W); es(p(v, 0x44, false, true, false), W);                 // D se suelta después: sigue siendo de Windows
        es(p(v, 0x44, true, false, false), A); es(p(v, 0x44, true, false, false), A); es(p(v, 0x44, false, false, false), A);              // D sola y repetida: Android
        es(p(v, 0xA4, true, false, false), A); es(p(v, 0x09, true, false, false), A); es(p(v, 0x09, false, false, false), A); es(p(v, 0xA4, false, false, false), A);   // Alt+Tab: Android
        es(p(v, 0xA0, true, false, false), A); es(p(v, LWin, true, false, false), W); ok &= v.Devueltas.Count == 1 && v.Devueltas[0].Key == 0xA0;   // Mayús y luego Win: Mayús pasa a Windows
        es(p(v, 0x53, true, false, true), Que.Nada | Que.Captura | Que.Mascara); es(p(v, 0x53, true, false, true), Que.Nada); es(p(v, 0x53, false, false, true), Que.Nada);   // Win+Mayús+S: captura de Android una vez
        es(p(v, 0xA0, false, true, true), W); es(p(v, LWin, false, true, true), W);
        es(p(v, LWin, true, false, false), W); es(v.Paso(0x53, 0x53, true, ref k, false, true, false), W); es(p(v, 0x53, false, true, true), W); es(p(v, LWin, false, true, true), W);   // Win+S sin Mayús: el de Windows
        k = 0x42; es(v.Paso(0x77, 0x42, true, ref k, false, false, false), A); es(v.Paso(0x77, 0x42, false, ref k, false, false, false), A);   // F8: Android, sin cambios
        es(p(v, 0xA0, true, false, false), A); es(p(v, LWin, true, false, false), W); es(p(v, LWin, false, true, true), W | Que.Mascara); es(p(v, 0xA0, false, true, false), W);   // Mayús puesta y Win: ni inicio ni menú de Windows
        es(p(v, LWin, true, false, false), W); es(p(v, 0xA0, true, false, true), W);                                                       // Copilot: Win, Mayús, F23
        es(p(v, F23, true, false, true), Gem); es(p(v, F23, true, false, true), Que.Nada); es(p(v, F23, false, false, true), Que.Nada);
        es(p(v, 0xA0, false, true, true), W); es(p(v, LWin, false, true, true), W);
        es(p(v, 0xA0, true, false, false), A); es(p(v, LWin, true, false, false), W);                                                      // Copilot: Mayús, Win, F23, y Win suelta antes
        es(p(v, F23, true, false, true), Gem); es(p(v, LWin, false, true, true), W); es(p(v, F23, false, false, false), Que.Nada); es(p(v, 0xA0, false, true, false), W);
        es(p(v, LWin, true, false, false), W); es(p(v, 0x4C, true, false, true), W);                                                       // Win+L: sus "arriba" se pierden en el bloqueo
        es(p(v, 0x41, true, false, false), A); es(p(v, 0x41, false, false, false), A); es(p(v, LWin, true, false, false), W); es(p(v, LWin, false, true, true), Ini);
        es(p(v, LWin, true, false, false), W); es(p(v, 0x4C, true, false, true), W); es(p(v, LWin, true, false, false), W); es(p(v, LWin, false, true, true), Ini);   // y lo primero al volver es Win sola
        es(p(v, 0x41, true, false, false), A); v.Olvidar(); es(p(v, 0x41, false, false, false), W);                                        // pierde el foco con A pulsada
        es(p(v, LWin, true, false, false), W); v.Olvidar(); es(p(v, LWin, false, true, true), W);                                          // pierde el foco con Win pulsada
        es(p(v, 0xA4, false, true, false), W);                                                                                             // pulsada en Windows antes de entrar: se suelta en Windows
        v.Entrar(true, false); es(p(v, 0x45, true, false, true), W); es(p(v, 0x45, false, true, true), W); es(p(v, LWin, true, true, true), W); es(p(v, LWin, false, true, true), W);   // Win ya venía pulsada: combina y no es "sola"
        es(p(v, LWin, true, false, false), W); es(v.Paso(F23, F23, true, ref k, false, true, false), W); es(p(v, F23, false, true, true), W); es(p(v, LWin, false, true, true), W);   // Win+F23 sin Mayús no es Copilot
        es(p(v, 0xA4, true, false, false), A); ok &= v.Tiene(0xA4); es(p(v, 0xA4, false, false, false), A); ok &= !v.Tiene(0xA4);
        es(p(v, F23, true, false, false), A); es(p(v, F23, false, false, false), A);                                                       // F23 sin Win no es Copilot
        es(p(v, LWin, true, false, false), W); es(p(v, Tab, true, false, true), Que.Nada | Que.Mascara | Que.AWindows);                     // Win+Tab: a Windows
        es(p(v, Tab, true, false, true), Que.Nada); es(p(v, Tab, false, false, true), Que.Nada); es(p(v, LWin, false, true, true), W);    // repetición y "arriba" tragados; Win no es sola
        v.TabPulsado = true; es(p(v, Tab, true, false, true), Que.Nada); es(p(v, Tab, false, false, true), Que.Nada); ok &= !v.TabPulsado;   // llegó de Windows con el Tab de Win+Tab puesto: ni rebota ni queda
        WinTab = false; es(p(v, LWin, true, false, false), W); es(p(v, Tab, true, false, true), W); es(p(v, Tab, false, true, true), W); es(p(v, LWin, false, true, true), W); WinTab = true;   // apagado: Vista de tareas
        k = 71; es(v.Paso(0x67, 0x47, true, ref k, false, false, false), A); k = 999; es(v.Paso(0x24, 0x47, false, ref k, false, false, false), A); ok &= k == 71;   // 7 del numérico: cambia de VK, se suelta el mismo código
        k = 28; es(v.Paso(0x0D, 0x1C, true, ref k, false, false, false), A); k = 96; es(v.Paso(0x0D, 0x1001C, true, ref k, false, false, false), A);     // las dos Intro a la vez
        es(v.Paso(0x0D, 0x1001C, false, ref k, false, false, false), A); ok &= k == 96; es(v.Paso(0x0D, 0x1C, false, ref k, false, false, false), A); ok &= k == 28;
        // Modo escritorio. Fuera del modo: Win+← es de Windows, Alt+F4 y Alt+Tab de Android (lo de siempre).
        es(p(v, LWin, true, false, false), W); es(p(v, 0x25, true, false, true), W); es(p(v, 0x25, false, true, true), W); es(p(v, LWin, false, true, true), W);
        es(p(v, 0xA4, true, false, false), A); es(p(v, F4, true, false, false), A); es(p(v, F4, false, false, false), A); es(p(v, 0xA4, false, false, false), A);
        v.Escritorio = true;
        const Que Ven = Que.Nada | Que.Ventana | Que.Mascara, Sel = Que.Nada | Que.Selector;
        Func<string, bool> ord = o => { n++; if (v.Orden == o) return true; Console.WriteLine("teclas: paso " + n + " orden " + v.Orden + ", se esperaba " + o); return false; };
        es(p(v, LWin, true, false, false), W);                                                                                             // Win+←, repetición, Win+↑, Win+↓, Win+→, Win+D
        es(p(v, 0x25, true, false, true), Ven); ok &= ord("izq"); es(p(v, 0x25, true, false, true), Que.Nada); ok &= ord(null); es(p(v, 0x25, false, false, true), Que.Nada);
        es(p(v, 0x26, true, false, true), Ven); ok &= ord("max"); es(p(v, 0x26, false, false, true), Que.Nada);
        es(p(v, 0x28, true, false, true), Ven); ok &= ord("abajo"); es(p(v, 0x28, false, false, true), Que.Nada);
        es(p(v, 0x27, true, false, true), Ven); ok &= ord("der"); es(p(v, 0x44, true, false, true), Ven); ok &= ord("escritorio");
        es(p(v, 0x5A, true, false, true), Ven); ok &= ord("disenos"); es(p(v, 0x5A, false, false, true), Que.Nada);                       // Win+Z: panel de diseños
        es(p(v, LWin, false, true, true), W); es(p(v, 0x27, false, false, false), Que.Nada); es(p(v, 0x44, false, false, false), Que.Nada);   // Win no es "sola"; las flechas suben después
        es(p(v, LWin, true, false, false), W); es(p(v, LWin, false, true, true), Ini);                                                     // Win sola sigue igual (el agente abre la ventana de apps)
        es(p(v, 0x25, true, false, false), A); es(p(v, 0x25, false, false, false), A);                                                     // ← sola: Android
        es(p(v, 0xA4, true, false, false), A); es(p(v, F4, true, false, false), Que.Nada | Que.Ventana); ok &= ord("cerrar");              // Alt+F4 una vez
        es(p(v, F4, true, false, false), Que.Nada); es(p(v, F4, false, false, false), Que.Nada); es(p(v, 0xA4, false, false, false), A);
        es(p(v, F4, true, false, false), A); es(p(v, F4, false, false, false), A);                                                         // F4 sola: Android
        es(p(v, 0xA4, true, false, false), A); es(p(v, Tab, true, false, false), Sel); ok &= ord("mover,1");                              // Alt+Tab, Tab mantenido, Mayús+Tab
        es(p(v, Tab, true, false, false), Sel); ok &= ord("mover,2"); es(p(v, Tab, false, false, false), Que.Nada);
        es(p(v, 0xA0, true, false, false), A); es(p(v, Tab, true, false, false), Sel); ok &= ord("mover,1"); es(p(v, Tab, false, false, false), Que.Nada); es(p(v, 0xA0, false, false, false), A);
        es(p(v, 0xA4, false, false, false), Que.Android | Que.Selector); ok &= ord("soltar,1"); ok &= !v.Tiene(0xA4);                     // soltar Alt: abre la marcada
        es(p(v, 0xA4, true, false, false), A); es(p(v, Tab, true, false, false), Sel); es(p(v, Tab, false, false, false), Que.Nada);       // Alt+Tab y Esc: cancelar
        es(p(v, Esc, true, false, false), Sel); ok &= ord("cancelar,1"); es(p(v, Esc, false, false, false), Que.Nada); es(p(v, 0xA4, false, false, false), A); ok &= ord(null);
        es(p(v, 0xA4, true, false, false), A); es(p(v, Tab, true, false, false), Sel); ok &= v.Olvidar(); ok &= !v.Olvidar();              // pierde el foco con la tira abierta
        es(p(v, Tab, false, false, false), W); es(p(v, 0xA4, false, false, false), W);
        es(p(v, LWin, true, false, false), W); es(p(v, Tab, true, false, true), Que.Nada | Que.Mascara | Que.AWindows); es(p(v, Tab, false, false, true), Que.Nada); es(p(v, LWin, false, true, true), W);   // Win+Tab sigue igual
        es(p(v, 0xA4, true, false, false), A); es(p(v, Tab, true, false, false), Sel); es(p(v, Tab, false, false, false), Que.Nada);       // Alt+Tab y Win: se cancela la tira
        es(p(v, LWin, true, false, false), W | Que.Selector); ok &= ord("cancelar,1"); es(p(v, 0xA4, false, true, true), W); es(p(v, LWin, false, true, true), W | Que.Mascara);   // Alt pasó a Windows: ni Inicio
        es(p(v, 0xA4, true, false, false), A); es(p(v, Tab, true, false, false), Sel); v.Escritorio = false;                               // el agente cae con Tab mantenido
        es(p(v, Tab, true, false, false), Que.Nada); es(p(v, Tab, false, false, false), Que.Nada); es(p(v, 0xA4, false, false, false), Que.Selector); ok &= ord("soltar,1"); v.Escritorio = true;
        v.Escritorio = false;
        Console.WriteLine(ok ? "teclas OK (" + n + " pasos)" : "teclas FALLA"); return ok ? 0 : 1;
    }
}
