# Surface Dual

**English** | [Español](README.es.md)

**Detach the keyboard and your Surface becomes an Android tablet. Attach it and you're back in Windows.**

Surface Dual runs Android 17 with Google Play in a Hyper-V virtual machine on Windows 11 devices with a Snapdragon X chip (ARM64 only).
Android really uses the device's GPU and video hardware, and while paused its processors are stopped (0 % CPU, measured).
It is an alternative to Windows Subsystem for Android (WSA), which Microsoft discontinued, for Snapdragon X (Windows on ARM) devices.

> **Experimental project.** Tested only on a Surface Pro 11 (Snapdragon X Elite), and the installer has not yet been tested
> end to end on another device (its self-tests pass). Use at your own risk. The installer creates a Windows restore point
> first and includes an uninstaller that undoes what it did.

## What it does

- **Keyboard off = Android, keyboard on = Windows.** When you go back to Windows, Android is paused.
  Measured: resume Android 0.1 s, pause it 4.9 s, cold boot about 10 s until Android is usable (it was 34 s before 1.0.22).
- **GPU-accelerated graphics** (the Snapdragon's Adreno, shared with Windows) and **hardware video decoding** inside Android.
- **Google Play**, with your Google account and regular apps.
- **Vulkan 1.2** for games and 3D apps (Unity/Unreal games, emulators, video and AI apps that prefer it), on the real
  Adreno GPU: 3DMark Wild Life runs to the end ("Maxed Out"). Mobile textures (ETC2/ASTC) are supported. Graphics use
  Mesa 26.3.1 (since 1.0.22).
- **Battery-minded display:** it switches by itself between 120, 60 and 48 Hz, and only the parts of the screen that change
  are sent to Windows.
- **Reading mode** for manga, manhwa and books: a quick-settings button that drops the display to 48 Hz while the page is still,
  turns off animations and puts unneeded work to sleep. It never uses grayscale.
- **Sound and microphone, cameras, screen rotation and sensors, Windows folders inside Android, and Chromecast.**
- **Tablet interface:** floating cards for notifications and quick settings, an app side panel, floating windows, split screen
  and Circle to Search.
- **Trackpad and touch gestures** (see [Gestures and keys](#gestures-and-keys)): with Android in front the whole trackpad
  belongs to Android (scroll, Recents, app switcher, pinch, all-apps window), and hold three fingers still on the screen for
  about 0.7 s to switch between Windows and Android (idea and first version by BeShO-ShO). `HKCU\Software\SurfaceDual`:
  `GestoDedos` (3, or 0 to turn it off) and `GestoMs` (700).
- **All-apps window** in the style of the Windows 11 Start menu, reorderable folders, right-click = app menu, and a Windows 11
  look (Microsoft Fluent icons, accent color, 150 ms animations).
- **Android desktop mode** (optional): app windows and a Windows 11 style taskbar ([details](#android-desktop-mode)).
- **Streaming:** Crunchyroll, Disney+, HBO Max, Paramount+, Prime Video, YouTube and Apple TV work (tested by the author
  with his own accounts). Netflix does not ([why](#why-netflix-does-not-work)).
- **Windows and Android as one computer:** files you delete in Android's shared folders go to the Windows Recycle Bin,
  images and files travel through the clipboard in both directions, and Android can print to your Windows printers.
- **Android sees the real hardware:** it reports the Surface's Qualcomm chip (read from Windows, e.g. X1E80100) instead of
  the emulator it was built from, so apps treat it as a real device. For example, the **Google Meet** app uses the real
  microphone and speaker in calls (it used a silent placeholder when it thought it was on an emulator).
- **Watched boot:** if Android hangs while starting, it restarts by itself.
- **Production build:** Android is not debuggable; only your own PC can connect to Android, with its key.

## Gestures and keys

**Trackpad, with Android in front** (no trackpad gesture sends you to Windows; with Windows in front the trackpad is Windows'):

| Gesture | What it does |
|---|---|
| Two fingers up/down | Scrolls the list under the pointer, with inertia. On the home screen, up opens the app drawer; in the drawer, down at the top closes it |
| Two fingers left/right | On the home screen, changes page (and opens/closes Discover; with Discover open, left goes back home); elsewhere, scrolls sideways |
| Three fingers up | Recents (stays open when you lift your fingers) |
| Three fingers down | Home (the app stays in Recents) |
| Three fingers left/right | App switcher like Windows 11: a strip of open apps moves one app per ~1.2 cm; lift to open the highlighted one, swipe back to the start and lift to cancel |
| Three-finger tap | All-apps window |
| Pinch (fingers together) | Home screen edit mode (spreading does nothing) |
| Four or five fingers | Nothing |

**Touch screen:** pinch on the home screen = edit mode; **tap twice with two fingers = screenshot** (turn off with
`HKCU\Software\SurfaceDual\CapturaDosDedos` = 0); hold three fingers still about 0.7 s = switch between Android and Windows.

**Keys, with Android in front:**

| Key | What it does |
|---|---|
| Windows | Home; on the home screen, the all-apps window |
| Windows + Tab | To Windows (Android pauses); from Windows, back to Android instead of Task View (untick "Win + Tab switches between Windows and Android" in the tray icon menu to get Task View back) |
| Copilot | Android's assistant ("Ask Gemini") |
| Print Screen, Windows + Shift + S | Android screenshot (F8 with Fn is unchanged) |

## Android desktop mode

Open quick settings and press **Desktop mode** (it then reads **Exit desktop mode**). Apps open in windows you can move,
resize, minimize, maximize and close, with a taskbar at the bottom: **Start** (all-apps window), pinned apps (right-click or
long-press an app and choose **Pin to taskbar** / **Unpin from taskbar**), open apps (dot = open, long bar = in front), and on
the right the network, battery, date and time (the network and battery open quick settings; the clock opens a calendar with
your notifications). Outside desktop mode Android stays a full-screen tablet. Known limit: a maximized window reaches under
the taskbar. To go back to Windows, use Windows + Tab or the three-finger hold.

Shortcuts in desktop mode: Windows = all-apps window; Windows + left/right = snap to half; Windows + up/down = maximize /
restore or minimize; Windows + Z = Snap layouts (halves, thirds, quarters); Windows + D or three fingers down = show desktop;
Alt + Tab = app switcher; Alt + F4 = close the window. Hovering a taskbar app shows a preview of its windows, and you can drag
pinned apps to reorder them. The Start menu sorts apps into groups; you can create, rename and delete groups and drag apps
between them.
When you attach the keyboard with Android in front you can choose **Android desktop mode**; detaching the keyboard leaves it.

## Battery (measured on a Surface Pro 11, whole device)

| Task (30 % brightness) | Android (Surface Dual) | Windows |
|---|---|---|
| Reading manga, one page every 10 s (unplugged, 10 min) | **2.37 W** (Mihon with Reading mode) | 3.83 W (Edge) |
| Watching YouTube full screen (on charger) | 11.28 W | 11.31 W (Edge) |

In this reading test, Android used **38 % less** power than Edge on Windows. YouTube uses the same on both.

## Requirements

- An **ARM64 device with a Qualcomm Snapdragon X** chip (Adreno GPU) running **Windows 11**. Only tested on a Surface Pro 11.
  **It does not work on Intel or AMD (x86/x64) PCs:** the installer checks this first and stops without changing anything.
- **16 GB of RAM** (Android takes 4 GB while it is on with 16 GB, 8 GB with 32 GB; `MemoriaVmGB` in `HKCU\Software\SurfaceDual` sets it by hand) and **64 GB of free disk space**.
  **With 16 GB, memory is tight.** Some testers with 16 GB had blue screens (error 0x139 in `dxgmms2.sys`, the Windows graphics
  memory manager) while using Android with memory almost full. That's why, on PCs with less than 24 GB, Surface Dual **freezes
  your Windows apps and frees their memory while Android is on screen** (browsers, Claude, Codex, Office, Teams, Discord,
  Spotify…, even if they live in the tray), and unfreezes them exactly as they were when you go back to Windows. If other
  virtual machines are running (Claude Cowork, WSL, Docker), it asks you to close them, because they can't be paused safely.
  Since 1.0.18 Android also gets **4 GB instead of 6** on these PCs: a tester with a 16 GB Surface (BeShO-ShO) saw Windows
  drop to about 60 MB free with 6 GB, and two days without problems with 4. The price: Android reloads some apps when you
  switch back to them. If you prefer 6 GB, turn on **More memory for Android** in the tray's quick panel (only shown on these
  PCs) and fully close your Windows programs while you use Android; it applies the next time Android starts.
  For the most stable experience, close heavy apps and other virtual machines before opening Android. With 32 GB none of
  this is needed.
- A Windows **administrator** account and an Internet connection: about 2.2 GB of Android is downloaded, plus Ubuntu and tools.
- Hyper-V. On Windows 11 **Home** the installer enables it **experimentally**, and only if you type `SI` to confirm.

## Installation

1. Download the `.zip` of the latest version from [Releases](../../releases) and extract it.
2. Double-click `instalador\Instalar.cmd` and choose the language: `2` = English (`1` = Spanish). It checks your device first
   and asks before changing anything.
3. If every check says "ok", type `YES` to install and accept the Windows prompt (UAC).
4. Wait. Building Android is the longest step: close to an hour (an estimate; it depends on your Internet). At the end, restart Windows once.
5. Detach the keyboard (or open "Android (Surface Dual)" from the Start menu), open Play Store and sign in with your Google account.

**Already installed? Updating is just as easy:** download the new version, extract it and double-click `instalador\Instalar.cmd`
(or `instalador\Actualizar.cmd`). It notices Surface Dual is already installed and only replaces the programs and the
Android home screen. Your Android apps and data stay as they are. If the new version changes something inside Android,
it shuts Android down once and rebuilds it (10-15 minutes), still keeping your apps and data.

**Automatic updates (since 1.0.22):** when you switch to Android, Surface Dual checks GitHub and tells you about a new
version and what's new. "Update now" downloads the official `.zip`, checks its SHA256 against the one GitHub publishes and
runs `Actualizar.cmd`. You can also check by hand with "Check for updates" in the tray panel or the tray icon menu.
Coming from 1.0.21 or earlier? Update by hand this one time with `Actualizar.cmd`.

The installer, Android and Surface Dual's own programs (tray icon, viewer, home screen, quick settings) all use the
language you choose. It installs to `C:\SurfaceDual`. If it stops, open `Instalar.cmd` again and it resumes where
it left off.

**Uninstall:** double-click `instalador\Desinstalar.cmd`. It undoes what the installer did, using the Windows state it recorded before installing.

## If something fails

Double-click `instalador\Diagnostico.cmd`. It only reads (changes nothing) and creates a `.zip` on your Desktop with what's
needed to find the problem: Windows version, RAM, graphics driver, blue-screen records and Surface Dual's logs. It removes
your user name, PC name, serial number, Wi-Fi names, emails and IP addresses. If there was a blue screen, it asks before
including the crash file; send that one privately. Open a GitHub Issue (or send a direct message) with the `.zip`.

## Known limitations

- Settings > About shows the model as `sdk_gphone64_arm64`: it is Google's official emulator image.
- YouTube goes up to 1080p60. Netflix does not work ([why](#why-netflix-does-not-work)).
- Android alarms do not ring while you are in Windows, because Android is paused.
- Bluetooth is off inside Android (Windows keeps the radio; Android's sound already goes through Windows). Because of that,
  three Settings screens close by themselves: Connected devices, Sound & vibration, and Help & feedback (reported by
  BeShO-ShO). All the other Settings screens work.

### Why Netflix does not work

Netflix opens and closes by itself a few seconds later. We traced it: when it starts, the Netflix app creates a security key
and checks who certified it. On a certified phone or tablet that key comes from a security chip approved by Google; in
Surface Dual it is created by software inside the virtual machine, so Netflix decides on the device itself to close.
Google's own check (Play Integrity) also fails, not even at its basic level: since Android 13 that level also requires
keys certified by Google.

The only ways around it would be faking another device's identity or using leaked keys. This project does not do that and
never will. **Use Netflix on Windows** (attach the keyboard), where it works normally. Other apps that require a
Google-certified device (some banking apps, for example) may not work either.

## Work in progress

- **Surface Dual Full** (in development, it can take a while): an optional mode for when you need all the memory and all the
  processor cores for Android. The Surface restarts straight into Android, with no Windows underneath, and when you shut
  Android down it starts Windows again. It is the same Android as always (same apps, accounts and files), only with the whole
  device for itself. The usual mode stays exactly as it is. Goals: BitLocker never asks for its key, and less battery use
  than Windows for the same task.
- **Surface Pro 12th Edition (Snapdragon X2):** since 1.0.21 Android starts in a *compatible mode* (drawn by the CPU,
  shown full screen by Windows) when the X2 graphics driver fails inside the virtual machine. We don't have that model, so
  it is fixed step by step from what its users report ([#11](../../issues/11)).

## How it works (short version)

Android runs inside a Windows virtual machine (Hyper-V), separate from your files. Under the hood: Hyper-V runs Google's official Android image with a custom Linux kernel (based on Microsoft's WSL kernel).
The GPU is shared through GPU-P and Mesa (D3D12). The Windows Viewer shows the screen and sends touch, pen and keyboard input;
small helpers connect sound, camera, sensors and folders over vsock. The Android image is downloaded from Google on your own
device, with your consent: this repository contains nothing from Google.

## Related projects

Other independent projects work on the same problem, each in its own way; one of them may fit you better. List shared with
[WSA-Reborn](https://github.com/likemusic/WSA-Reborn#related-projects) ([#15](../../issues/15)); see each project for what it supports.

Newer Android on Microsoft's WSA host:

- [likemusic/WSA-Reborn](https://github.com/likemusic/WSA-Reborn)
- [wesmar/wsa-next](https://github.com/wesmar/wsa-next)
- [Ognisty321/WSA-AOSP](https://github.com/Ognisty321/WSA-AOSP)
- [JasonHuang79/WSA-AOSP16](https://github.com/JasonHuang79/WSA-AOSP16)

Android apps on the desktop without Microsoft's host:

- [thisisthepy/desktop-subsystem-for-android](https://github.com/thisisthepy/desktop-subsystem-for-android)
- [RoutineMiku/apkstart](https://github.com/RoutineMiku/apkstart)
- [harkhowalia-1/MacSubsystemForAndroid](https://github.com/harkhowalia-1/MacSubsystemForAndroid)

Stock WSA (Android 13) builds and tools: [MustardChef/WSABuilds](https://github.com/MustardChef/WSABuilds), [LSPosed/MagiskOnWSALocal](https://github.com/LSPosed/MagiskOnWSALocal), [wesmar/WSAPatch](https://github.com/wesmar/WSAPatch), [cinit/WSAPatch](https://github.com/cinit/WSAPatch), [WSA-Community/WSA-Linux-Kernel](https://github.com/WSA-Community/WSA-Linux-Kernel), [Will0wn/WSALoader](https://github.com/Will0wn/WSALoader).

## Support the project

If you find it useful, you can support it with this repository's **Sponsor** button. Thank you!

## License and notices

Surface Dual's own code is under the [MIT license](LICENSE). Third-party components keep their own licenses; see
[instalador/LICENCIAS.md](instalador/LICENCIAS.md) (the Linux kernel is GPL-2.0 and its source is in `RutaA/fase4/kernel_*`).

Independent project, not affiliated with Microsoft, Google or Qualcomm. Surface and Windows are trademarks of Microsoft;
Android and Google Play are trademarks of Google; Qualcomm, Snapdragon and Adreno are trademarks of Qualcomm Technologies, Inc.

The Android image with Google Play is licensed by Google under the Android SDK License Agreement
(https://developer.android.com/studio/terms), which you accept when installing; complying with it is your responsibility.
