# Volver a Windows desde Android en Hyper-V: cierra el Visor y el audio y pausa la VM (0 % de CPU; iniciar.ps1 la reanuda).
# Un fallo no corta el resto: queda en %TEMP%\surfacedual_pausar.log y el script sale con 1.
$n = 'SurfaceDualAndroid'; $f = @()
Get-Process VisorVM, HvAudio, HvCamara, HvSensores, HvMdns -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue -ErrorVariable +f
# Visor muerto de golpe con Android delante: Windows quedaba a 48 Hz, sin giro y con el umbral de ahorro al 100 %.
Get-Process VisorVM -ErrorAction SilentlyContinue | Wait-Process -Timeout 5 -ErrorAction SilentlyContinue
try { & (Join-Path $PSScriptRoot 'congelar.ps1') -Accion Descongelar } catch { }   # Visor ya cerrado: los programas de Windows, tal como estaban
Start-Process (Join-Path $PSScriptRoot 'host\VisorVM.exe') '--restaurar' -Wait -ErrorAction SilentlyContinue -ErrorVariable +f
# Antes de pausar, HvCarpetas pide a sdcarpetas soltar las carpetas de Windows (si no, un escaneo de MediaProvider en curso borra filas de MediaStore); espera hasta 190 s.
if ([IO.File]::Exists('\\.\pipe\SurfaceDualCarpetas')) { for ($i = 0; $i -lt 10; $i++) {   # una conexión por petición a la tubería de HvCarpetas (HiloQuieto): la respuesta es un byte 1 y desistir es cerrarla
  $c = New-Object IO.Pipes.NamedPipeClientStream('.', 'SurfaceDualCarpetas', [IO.Pipes.PipeDirection]::InOut, [IO.Pipes.PipeOptions]::Asynchronous)
  try { $c.Connect(5000); $b = New-Object byte[] 1; $t = $c.ReadAsync($b, 0, 1); $sinCarpetas = -not ($t.Wait(195000) -and $t.Result -eq 1) } catch { $sinCarpetas = $true } finally { $c.Dispose() }
  if (-not $sinCarpetas) { break } } }   # un escaneo largo: hasta ~30 min
if ($sinCarpetas) { $f += 'carpetas en uso 30 min: no se pausa (pausar.ps1 otra vez cuando acabe el escaneo)' }
elseif ((Get-VM -Name $n -ErrorAction SilentlyContinue -ErrorVariable +f).State -in 'Running', 'Paused') {
  # HvCarpetas sigue vivo: que no reintente contra la VM en pausa (VmActiva, HvPuente.cs); y el flanco de pausa para los ayudantes. Solo si se va a pausar.
  $a = $null; [void][Threading.EventWaitHandle]::TryOpenExisting('Local\SurfaceDualVmActiva', [ref]$a); $p0 = $null; [void][Threading.EventWaitHandle]::TryOpenExisting('Local\SurfaceDualVmPausada', [ref]$p0)
  if ($a) { [void]$a.Reset() }; if ($p0) { [void]$p0.Set() }
  if ((Get-VM -Name $n).State -eq 'Running') { Suspend-VM -Name $n -ErrorAction SilentlyContinue -ErrorVariable +f }
  if ((Get-VM -Name $n).State -ne 'Paused') { if ($a) { [void]$a.Set() }; if ($p0) { [void]$p0.Reset() } }   # no pausó: los ayudantes siguen con la VM
}
if ($f) { $f | ForEach-Object { "{0:s} pausar.ps1: {1}" -f (Get-Date), $_ } | Add-Content (Join-Path $env:TEMP 'surfacedual_pausar.log'); exit 1 }
