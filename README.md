# Blacks BlackBox - [▣] ᚠᛟᚱᚲ

Android app virtualization fork focused on modern Android compatibility and practical validation workflows.

**In short**: Android 14+ support, Android 16 network/compat hardening, QoL improvements, and slight privacy hardening!

### Links

- **Repository:** https://github.com/FilipinoCollabEmtech/VirtualRoot
- **Release APK (rolling latest):** https://github.com/FilipinoCollabEmtech/VirtualRoot/releases/download/latest/VirtualRoot.apk
- **Releases page:** https://github.com/FilipinoCollabEmtech/VirtualRoot/releases
- **Control API docs:** https://github.com/FilipinoCollabEmtech/VirtualRoot/blob/main/docs/CONTROL_API.md


## VirtualRoot control surface (container power, no real root)

This fork adds an external, token-gated JSON-RPC 2.0 control API that runs inside the host app
(VirtualRoot) and exposes container-level access to guest apps without real root or fake-root
spoofing:

- **Control API** – loopback HTTP (`GET /capabilities`, `POST /rpc`) plus an abstract Unix socket,
  configured in `<files>/vr-debug/control-config.json` (enabled, token, bind, port, read-only,
  allow-memory-write, socket). Read-only by default; memory writes are off by default.
- **Guest registry & processes** – installed guests with real host-readable data roots
  (`<virtualRoot>/data/user/0/<pkg>/…`), external roots, and all running processes with
  `/proc/<pid>/cmdline` and uncapped `/proc/<pid>/maps`.
- **Filesystem bridge** – list/stat/read/write/mkdir/rename/delete, chunked push/pull, zip
  import/export, path resolution and watch on virtual paths (`/data/data/<pkg>/…`,
  `/sdcard/…`, `/sdcard/Android/data/<pkg>/…`).
- **Data visibility & modification** – guest files are real files owned by the host app:
  external data under
  `/storage/emulated/0/Android/data/com.onebitmonochrome.blacksbbox/files/blackbox/storage/emulated/<userId>/`
  is browsable from a file manager/PC, while internal `/data/data` data lives in VirtualRoot's
  private sandbox and is readable/writable through the control API/Console (`fs.*`) rather than
  other apps or unrooted `adb shell`. Reads work in the default read-only mode; set
  `readOnly=false` to modify files, plus `allowMemoryWrite=true` for memory writes. See
  [docs/CONTROL_API.md](docs/CONTROL_API.md#where-guest-data-is-and-can-you-see-or-modify-it).
- **Memory API (read-first)** - maps, chunked reads, value scans (int/float/double/string/hex),
  refine, paginated sessions, scan-hit read-back snapshots (moved ART heap hits stay readable via
  `mem.read`), and guarded + verified writes behind explicit switches.
- **Native hooks & patch plugins** – Dobby entry hooks on any native symbol per guest process
  (hit counters + last-argument snapshots) and named patches (`memWrite`, `fsWrite`, `fsDelete`)
  with validation, backups, dry-run and one-call revert.
- **Scripting, triggers & observability** – host-side JSON step scripts (`call`, `set`, `log`,
  `sleep`, `if`, `loop`, `fail`), persisted triggers (`interval`, `procStart`, `procStop`,
  `pathExists`, `fileChange`, `memValue`, `hookHit`) running scripts/actions, NDJSON event stream,
  counters and guest metrics.
- **Guest management & multi-instance** – launch/stop/clear-data, virtual users (instance slots)
  and cloning an installed guest into another instance.
- **CLI shim** – `python tools/vrctl.py` (no `run-as` needed): `adb forward tcp:8765 tcp:8765`,
  then `vrctl.py --token <token> capabilities|guests|processes|fs|mem|hooks|patch|script|trigger|obs|config|log`.

The old fake-root spoofing (uid 0 / fake `su` / libc hooks) was removed because it broke WebView
and other components that refuse to run in privileged processes. The server is managed from the
**Control Console** (overflow menu → *Control Console*).

See **[docs/CONTROL_API.md](docs/CONTROL_API.md)** for the full method reference, path mapping,
limits and security notes.


## Why this fork? + Scope

I made this fork to make the apps I actually care about usable in a virtualized setup.

- Priority target: BlackBox working in Work Profile + Instagram support

- Not everything works yet (and it might never fully do). This fork is deliberately focused on apps I use.

- I *might* take requests if an app is genuinely needed.
- No game support for now (it’s a whole different level of work) besides Hill Climb Racing and Geometry Dash Lite. (Used for testing the BlackBox).


## Changes vs BlackBox & NewBlackbox

- Work profiles now work 100% in my validation path

- Android 14+/16 compatibility hardening via additional/updated system-service hooks (e.g. Credential Manager, IME/InputMethodManager, telephony registry)

- Privacy-first behavior tightened in PackageManager surfaces, with an explicit opt-in compatibility fallback toggle (`host_signing_fallback`)

## Changelog

<details>
<summary>15.12.26 - 4.9 - Stable Beta: Browser, WebView, Backup, Restore and more!</summary>

### Adblock via VPN Toggle
The BBox now blocks ads with a DNS filter through Android’s local VPN. It checks for a new filter list when you turn it on or open BlackBox, then about every 4 hours while BlackBox stays active.

### Backup, Restore, Cloning and Android IDs
Apps can be exported as `.00z` packages, with or without their data, and restored later! I also made app discovery and APK/APKS installation more reliable. Virtual Android IDs stay the same between launches.

### WebView and Browser
Every virtual process gets its own WebView data directory. I tested an embedded login and cache flow on Android 12, plus cloned Brave 1.88.136 and Firefox 155.0.1.

### A few more things
The Freeze button can be moved by holding it, and its position is saved. I also improved Gallery and MediaStore handling.

</details>

---

---

<details>
<summary> 10.05.26 - 4.7 Update: .apks support and gallery reworked and updated slightly </summary>

### Gallery . ݁₊ ⊹ . ݁˖ . ݁

Gallery preview now exposes a ```Share to app``` sheet inside Black's B-Box. Images and videos are shared as URIs, and the selected app is started with temporary read permission when it supports the content type. (Beta, at best)

#### APKS / Split APK install
Added support for installing `.apks` bundles inside Black's B-Box.

If you have a split APK bundle, rename it to `.apks` and install it from inside Black's B-Box through the normal import flow.
</details>

---

<details>
<summary> 30.03.26 - 4.6 Update: Freezing, Device Spoofing, and Media Sharing  </summary>

### Gallery . ݁₊ ⊹ . ݁˖ . ݁

Added a ```Send to BlackBox Gallery``` share target that lets users send photos and videos from the phone’s gallery into the virtualized B-Box.

Also includes a barebones gallery app inside Black's B-Box. It even plays videos!
Barebones, but it works!

#### Freeze ₊˚｡⋆❆⋆｡˚₊

Added a freezer button that lets you instantly freeze and kill a running app.

Ending Instagram doomscrolling with a single click. It is satisfying to do to be honest.
>Settings -> ```Freeze App instantly```

Also added an auto-freeze feature that can automatically freeze apps when you leave BlackBox.
>Main view -> Snowflake button

Lastly you can choose per app whether it should be excluded from auto-freeze, so selected apps stay running while everything else is frozen automatically. A bit janky, but it works.

>Enable auto-freeze -> Long-press app in Black’s B-Box -> ```Freeze Options```

#### 𝔻𝕖𝕧𝕚𝕔𝕖 𝕊𝕡𝕠𝕠𝕗𝕚𝕟𝕘

Added device spoofing, so apps inside BlackBox can see a custom device model, manufacturer, and Android ID.
>Main view -> More options menu -> ```Device Spoofing```
</details>

---

<details>
<summary> 27.03.26 - Browser works now </summary>

Brave Browser now runs inside Black’s B-Box on Android 16 (launches successfully and reaches the home/new-tab screen).
</details>

---

## Current status

- Builds successfully with `:app:assembleDebug`
- Targets physical ARM64 devices as the primary test path
- Smoke install+launch flow validated for main + work profiles
- VPN mode intentionally disabled on Android 14+ until full forwarding is implemented, it was simply not working


## Project goals (maybe)

- Improve Android 14+/16 app compatibility (system-service enforcement + crash fixes)
- Keep validation practical: smoke install/launch runs that produce logs + screenshots
- Support both main profile and work profiles (multi-user aware)
- Prefer privacy-first defaults, with explicit opt-in compatibility fallbacks when needed


## Quick start

```bash
./gradlew :app:assembleDebug

adb devices
adb -s YOUR_DEVICE_SERIAL install --user 0 -r app/build/outputs/apk/debug/BlackBox_*_universal-debug.apk
```

Replace `0` with the Android user ID of the work profile when installing there.

The build includes `arm64-v8a` and `armeabi-v7a`; x86/x86_64 are not currently supported.


## VirtualRoot (this fork)

This fork is published as **VirtualRoot**. It keeps the BlackBox virtualization engine and adds a
fake-root layer plus in-process introspection so the behaviour can be verified on a stock,
unrooted device (primary target: Android 8.1 / API 27, arm64-v8a).

### CI-only builds and stable signing

Every build is produced by GitHub Actions (`.github/workflows/android.yml`) on push to `main`:

- `versionCode = 1000 + run_number`, `versionName = 5.0.<run_number>` (auto-incrementing)
- release APK is signed with one persistent keystore (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`,
  `KEY_ALIAS`, `KEY_PASSWORD` repository secrets), so every build installs as an in-place update
- artifacts are uploaded per run and the rolling `latest` release asset is updated at
  `https://github.com/FilipinoCollabEmtech/VirtualRoot/releases/download/latest/VirtualRoot.apk`

### Fake root

Fake root is a per-profile toggle (Settings -> Fake Root, or the Debug Root Console), enabled by
default and latched per guest process when the guest Application is bound. Changing the toggle
affects guest apps after they are restarted. When enabled, guest processes observe:

- **Identity**: `Binder.getCallingUid()` returns `0` for calls originating from the guest's own
  uid; libc `getuid/geteuid/getgid/getegid/getresuid/getresgid` return `0`, which also covers
  `android.system.Os` and (on Android 8.1) `Process.myUid()`.
- **Fake `su` and shell tools**: `Runtime.exec` / `ProcessBuilder` calls are intercepted at
  `java.lang.UNIXProcess.forkAndExec` and rewritten to `/system/bin/sh <host files>/fakeroot/fake_root.sh`
  for `su`, `which su`, `command -v su`, `id`, `whoami`, `getprop ro.*/service.*`, `magisk`,
  `magiskhide`, and `sh -c` root commands. A generated `fakeroot/bin` directory with wrappers
  (`id`, `whoami`, `su`, `which`, `getprop`, `magisk`, `magiskhide`) is prepended to the child
  `PATH`, so compound `sh -c "id; whoami"` commands work as well.
- **Root artifacts**: `access/faccessat/stat/lstat/fstatat` in libc, `UnixFileSystem.getBooleanAttributes0` /
  `checkAccess0` in Java, and `Os.access`/`Os.stat`/`Os.lstat` hooks make common `su`/Magisk paths
  and directories appear present (owned by `0:0`, executable / `S_IFDIR` for directories).
- **Properties and Build fields**: `ro.debuggable=1`, `ro.secure=0`, `ro.build.tags=test-keys`,
  `ro.build.type=userdebug` and related root properties via native `__system_property_get` and
  `SystemProperties`; `Build.TAGS` = `test-keys`, `Build.TYPE` = `userdebug`.
- **Packages and permissions**: root manager packages (Magisk, SuperSU, KingRoot, ...) are
  synthesized by the PackageManager proxy, and permission checks return `GRANTED`.

Limitations: the exec hook targets `java.lang.UNIXProcess.forkAndExec` (the process implementation
used on Android 8.1 / API 27). Android 10+ moved process spawning to `ProcessImpl`; identity,
artifact and property spoofing still apply there, but fake `su` exec rewriting is not wired up for
Q+ yet.

### Debug Root Console

Main screen -> overflow menu -> **Debug Root Console**:

- toggle fake root for the current profile (same setting as Settings)
- list running guest processes (`<hostPackage>:p<N>`) and installed helper/wrapper files
- **Run In-Process Diagnostics** sends a request through a file mailbox
  (`<host files>/vr-debug/requests`) to the agent inside every running guest process and shows the
  aggregated self-test report (identity, native libc probes + hook counters, fake `su` outputs, root
  artifacts, properties, synthetic packages, permission checks, helper files)
- **Copy Report** copies the full report to the clipboard

The mailbox is used because guest processes are same-UID siblings of the host process rather than
its children. The guest agent watches the mailbox with a `FileObserver` and a 2-second poll
fallback, answers on a worker thread, and writes responses atomically.

### In-process introspection API

Guest code (or tests running inside a guest process) can call
`top.niunaijun.blackbox.fake.debug.VirtualRootDebug` directly:

```java
boolean enabled = VirtualRootDebug.isFakeRootEnabled();
Map<String, String> snap = VirtualRootDebug.snapshot();
String report = VirtualRootDebug.selfTestReport();   // PASS/FAIL lines + summary
String json = VirtualRootDebug.selfTestJson().toString();
String nativeDiag = VirtualRootDebug.nativeDiagnostics(); // live libc probes + hook hit counters
```

`selfTest()` conditions its expectations on the profile's fake-root state: enabled expects uid `0`,
fake `su`, visible root artifacts and `test-keys`; disabled expects ordinary unprivileged values.
All methods are safe to call from any thread and never throw.

## Credits

- Black00Z - Blacks BlackBox
- ALEX5402 - NewBlackbox
- asLody - VirtualApp
- didi - VirtualAPK
- jmpews - Dobby
- hexhacking - xDL
- CodingGay - BlackReflection
- tiann - FreeReflection

Made with (a lot of) Legacy Code and AI.
