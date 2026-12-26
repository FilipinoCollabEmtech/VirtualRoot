# VirtualRoot Control API (v1)

- **Repository:** https://github.com/FilipinoCollabEmtech/VirtualRoot
- **Release APK (rolling latest):** https://github.com/FilipinoCollabEmtech/VirtualRoot/releases/download/latest/VirtualRoot.apk
- **Releases page:** https://github.com/FilipinoCollabEmtech/VirtualRoot/releases
- **Control API docs:** https://github.com/FilipinoCollabEmtech/VirtualRoot/blob/main/docs/CONTROL_API.md

VirtualRoot exposes a stable, versioned JSON-RPC 2.0 control surface that runs inside the host
app. It gives you container-level ("root-like", no real root) access to installed guest apps:

- **Control API & CLI** - loopback HTTP (`GET /capabilities`, `POST /rpc`) plus an abstract Unix
  socket, token-authenticated and gated by `readOnly` / `allowMemoryWrite`, configured in
  `<files>/vr-debug/control-config.json` and managed from the in-app **Control Console**; CLI shim
  `tools/vrctl.py` (`capabilities|guests|processes|fs|mem|hooks|patch|script|trigger|obs|config|log`).
- **Guest registry & process discovery** - packages, virtual ids, real host-readable data /
  external roots, running processes (main, `:BlockmanGo`, `:ipc`, ...), `/proc/<pid>/cmdline` and
  uncapped `/proc/<pid>/maps`.
- **Guest filesystem bridge** - list / stat / read / write / mkdir / rename / delete, chunked
  push & pull, zip import/export, path resolution and change watching on every guest's data and
  external directories.
- **Data visibility & modification** - internal guest data is real files inside VirtualRoot's
  private sandbox (readable/writable through `fs.*`/Console, not unrooted `adb shell` or other
  apps); external guest data is directly browsable on shared storage. Read-only by default;
  filesystem mutations require `readOnly=false`, memory writes also require `allowMemoryWrite=true`.
- **Memory access (read-first)** – region listing, chunked reads, value scans (byte, word, dword,
  qword, float, double, string, hex), refinement, paginated results, and guarded + verified
  writes behind three independent switches.
- **Native hooks & patch plugins (priority 5)** – Dobby entry instrumentation of any native
  symbol (e.g. `open` in `libc.so` or an exported function of a game library) with call counters
  and last-argument snapshots, plus named patch plugins (`memWrite`, `fsWrite`, `fsDelete`) that
  validate, back up and revert their changes.
- **Scripting, automation & triggers (priority 6)** – host-side JSON step scripts (`call`, `set`,
  `log`, `sleep`, `if`, `loop`, `fail` with `{{variable}}` substitution) and persisted triggers
  (`interval`, `procStart`, `procStop`, `pathExists`, `fileChange`, `memValue`, `hookHit`) that
  run a script or inline steps when a condition fires.
- **Observability (priority 7)** – NDJSON event stream + in-memory ring, atomic counters and
  host/guest metrics snapshots (`obs.events`, `obs.metrics`, `obs.guest`).
- **Guest management & multi-instance (priority 8)** – `guests.launch`, `guests.stop`,
  `guests.clearData`, virtual-user (instance) management (`guests.users`, `guests.createUser`,
  `guests.deleteUser`) and `guests.clone` to install an existing guest into another instance.

Fake-root spoofing (uid 0, fake `su`, libc identity hooks) was **removed**: guest processes see
the real host uid, which keeps WebView and other security-sensitive components working.

> Status: API version 1 implements priorities 1–8 of the roadmap. `GET /capabilities` reports the
> available feature groups under `features`.

---

## 1. Enabling and connecting

The control server starts automatically with the host app (`VirtualRoot`) and its configuration
is stored at:

```
/data/data/com.onebitmonochrome.blacksbbox/files/vr-debug/control-config.json
```

(also shown in **Control Console**: overflow menu → *Control Console*).

Default configuration:

| Field | Default | Meaning |
|---|---|---|
| `enabled` | `true` | Start the HTTP listener |
| `bind` | `127.0.0.1` | HTTP bind address (loopback only by default) |
| `port` | `8765` | HTTP port |
| `readOnly` | `true` | Rejects every mutating method (fs writes, mkdir, rename, delete, push, zip import, transfer write/delete, memory write, guest launch/stop/clearData/users/clone, hook install/uninstall/clear, patch save/delete/apply/revert, script save/delete, trigger save/delete/enable/reset, obs.events.clear) |
| `allowMemoryWrite` | `false` | Memory writes need this **and** `readOnly=false` |
| `socketEnabled` | `true` | Start the abstract Unix socket listener |
| `token` | random 48-hex | Required for every request |

Everything can be changed in the Control Console or with `config.set` (authenticated).

### HTTP

```sh
adb forward tcp:8765 tcp:8765
TOKEN=...                                   # copy from Control Console
curl -s -H "Authorization: Bearer $TOKEN" http://127.0.0.1:8765/capabilities
curl -s -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
     -d '{"jsonrpc":"2.0","id":1,"method":"guests.list","params":{}}' \
     http://127.0.0.1:8765/rpc
```

- `GET /health` → `{"ok":true,...}` (no auth, for port checks only).
- `GET /capabilities` → capability document (auth required).
- `POST /rpc` → JSON-RPC 2.0 request or batch (auth required).
- Auth: `Authorization: Bearer <token>`, `X-VR-Token: <token>` or `?token=<token>`.
- `401` on missing/invalid token, `404` for unknown paths, `413` for bodies > 32 MiB.

### Abstract Unix socket

In-device clients can connect to abstract socket `virtualroot-control-<hostPackage>` (default
`virtualroot-control-com.onebitmonochrome.blacksbbox`) using `android.net.LocalSocket` with
`setName(...)` (or `@virtualroot-control-...` from native code). It speaks newline-delimited JSON:
send one JSON-RPC request per line with an extra `"token"` field; read one JSON-RPC response line.

### CLI shim (`tools/vrctl.py`)

Python 3 stdlib only, no `run-as` needed; talks to the forwarded HTTP endpoint.

```sh
python tools/vrctl.py --token $TOKEN capabilities
python tools/vrctl.py --token $TOKEN guests
python tools/vrctl.py --token $TOKEN processes --package com.sandboxol.indiegame.bedwar
python tools/vrctl.py --token $TOKEN fs ls com.bedwars.patcher.bedwars_patcher --recursive
python tools/vrctl.py --token $TOKEN fs pull com.sandboxol.indiegame.bedwar \
       /sdcard/Android/data/com.sandboxol.indiegame.bedwar/files/res.pack --out res.pack
python tools/vrctl.py --token $TOKEN mem scan --package com.sandboxol.indiegame.bedwar \
       --type dword --value 1000 --writable-only

# priority 5-8
python tools/vrctl.py --token $TOKEN hooks install -p com.sandboxol.indiegame.bedwar --symbol open
python tools/vrctl.py --token $TOKEN hooks poll -p com.sandboxol.indiegame.bedwar
python tools/vrctl.py --token $TOKEN hooks uninstall -p com.sandboxol.indiegame.bedwar --handle 1
python tools/vrctl.py --token $TOKEN patch save mypatch '@mypatch.json'
python tools/vrctl.py --token $TOKEN patch apply --name mypatch --dry-run
python tools/vrctl.py --token $TOKEN patch apply --name mypatch
python tools/vrctl.py --token $TOKEN patch revert mypatch
python tools/vrctl.py --token $TOKEN script save wait-10s '@script.json'
python tools/vrctl.py --token $TOKEN script run wait-10s
python tools/vrctl.py --token $TOKEN trigger save heartbeat '@trigger.json'
python tools/vrctl.py --token $TOKEN trigger list
python tools/vrctl.py --token $TOKEN obs metrics
python tools/vrctl.py --token $TOKEN obs events --limit 20
python tools/vrctl.py --token $TOKEN guests users
python tools/vrctl.py --token $TOKEN guests create-user 10
python tools/vrctl.py --token $TOKEN guests clone com.sandboxol.indiegame.bedwar --to 10
python tools/vrctl.py --token $TOKEN guests launch com.sandboxol.indiegame.bedwar --user 10
python tools/vrctl.py --token $TOKEN guests stop com.sandboxol.indiegame.bedwar --user 10
```

The token may alternatively be set via `VR_TOKEN` or stored in `~/.vrctl-token`.

---

## 2. JSON-RPC conventions

Request: `{"jsonrpc":"2.0","id":1,"method":"fs.list","params":{...}}`
Response: `{"jsonrpc":"2.0","id":1,"result":{...}}` or
`{"jsonrpc":"2.0","id":1,"error":{"code":-32003,"message":"..."}}`.

| Code | Name | Meaning |
|---|---|---|
| -32600 | invalid request | malformed request |
| -32601 | method not found | unknown method |
| -32602 | invalid params | bad / missing parameters |
| -32603 | internal error | unexpected host error |
| -32700 | parse error | body is not JSON |
| -32002 | not found | guest, path, process, session or transfer not found |
| -32003 | read only | mutating method rejected because `readOnly=true` |
| -32004 | guest unavailable | no running process for the target guest, or no agent response |
| -32005 | too large | request / transfer exceeds limits |
| -32006 | write not allowed | memory write rejected because `allowMemoryWrite=false` |
| -32007 | guest error | the in-process guest agent reported an error |

Addresses may be passed as JSON integers or `"0x..."` strings. Byte buffers use lowercase hex
strings (memory) or Base64 (filesystem/wire).

Every call is recorded in the audit log (`<files>/vr-debug/control-access.log`, request params
summarized; tokens and large buffers are redacted).

---

## 3. Method reference

### `ping`, `capabilities`, `config.get`, `config.set`

- `capabilities` returns `apiVersion: 1`, `name`, `protocol`, `device`, `host`, `features`,
  `config` (without token), `auth`, `transports`, `layout` (root paths and mapping rules),
  `methods`, and a compact `guests` list (`package`, `label`, `state`, `pids`, `dataRoot`,
  `externalDataRoot`).
- `config.get` returns the configuration including `token`.
- `config.set` accepts any of `enabled`, `readOnly`, `allowMemoryWrite`, `socketEnabled`, `bind`,
  `port` (1024–65535), `token` (≥ 8 chars), `rotateToken: true`. Returns the new configuration
  (including the new token). Listener changes apply immediately.

### Guests & processes

| Method | Params | Result |
|---|---|---|
| `guests.list` | `userId?` | `host`, `virtualRoot`, `externalVirtualRoot`, `guests[]` (see below), `processes[]` |
| `guests.get` | `package`, `userId?` | one guest object |
| `guests.processes` | `package?`, `userId?` | `processes[]`, `count` |
| `guests.launch` | `package`, `userId?` | **mutation** - starts the guest (waits up to 8 s for its heartbeat), returns `launched`, `running`, `pids[]`, `processes[]` |
| `guests.stop` | `package`, `userId?`, `process?` | **mutation** - stops the guest (BlackBox stop + SIGKILL of leftover same-UID guest processes, with a short settle window for late/respawning processes), returns `stopped`, `killedPids[]`, `remaining` |
| `guests.clearData` | `package`, `userId?`, `scope?` (`all`/`data`/`external`/`cache`) | **mutation** – clears data (refused while the guest runs), returns `cleared[]`, `bytesFreed` |
| `guests.users` | – | virtual users / instance slots: `id`, `status`, `name`, `createTime`, `current`, `guestCount`, `dataRoot`, `externalRoot` |
| `guests.createUser` | `userId` (1–999) | **mutation** – creates an instance slot (`created`, `existed`, `id`, ...) |
| `guests.deleteUser` | `userId` (≥ 1) | **mutation** – deletes an instance slot, its packages and data |
| `guests.clone` | `package`, `toUserId`, `fromUserId?` (0) | **mutation** – installs an already-installed guest into another virtual user, returns `cloned`, `apkPath`, `dataRoot`, ... |
| `proc.info` | `pid` | one process (live `/proc` cmdline) |
| `proc.cmdline` | `pid` | `pid`, `cmdline` |
| `proc.maps` | `pid`, `region?`, `perms?`, `offset?`, `limit?` (0 = uncapped) | full `/proc/<pid>/maps` entries |

Guest object fields: `package`, `label`, `userId`, `uid`, `versionName`, `versionCode`, `apkPath`,
`apkExists`, `sourceDir`, `sourceDirExists`, `dataRoot`, `dataRootExists`, `externalDataRoot`,
`externalRoot`, `deDataRoot`, `virtualDataPath`, `virtualExternalDataPath`, `roots` (all scope
roots), `processes[]`, `pids[]`, `running`, `state` (`running` / `stopped`).

**Multi-instance model.** Every virtual user (`/data/user/<userId>/…`) is an independent
instance slot. User `0` is the default instance. `guests.clone` re-installs a guest's APK for
another user: it looks for the APK in the virtual `data/app/<pkg>/base.apk` copy, the guest's
package record (`sourceDir`) or the host package manager, then calls the BlackBox installer for
the target user. Create the target user first (`guests.createUser`). Each instance has its own
data root (`<virtualRoot>/data/user/<userId>/<pkg>`), external data root and processes; use
`userId` on `fs.*`, `mem.*`, `hooks.*`, and `guests.*` calls to select it. Apps with split APKs
are cloned from their base APK only.

Process object fields: `pid`, `bpid` (guest-side pid), `buid`, `guestPackage`, `guestProcess`
(e.g. `com.sandboxol.indiegame.bedwar:BlockmanGo`), `userId`, `cmdline`, `startedAt`,
`updatedAt`, `stale`, `source` (`heartbeat` from the in-process agent, or `activityManager`).

### Filesystem bridge (`fs.*`)

Paths are resolved against the selected guest (`package`, `userId` default 0, `scope` default
`data`) or can be given as a **virtual absolute path**, in which case `package` is derived:

| Virtual path | Real host path |
|---|---|
| `/data/data/<pkg>/…` | `<virtualRoot>/data/user/<userId>/<pkg>/…` |
| `/data/user/<n>/<pkg>/…` | `<virtualRoot>/data/user/<n>/<pkg>/…` (`n` selects the user) |
| `/sdcard/…` | `<externalVirtualRoot>/storage/emulated/<userId>/…` |
| `/sdcard/Android/data/<pkg>/…` | `<externalVirtualRoot>/storage/emulated/<userId>/Android/data/<pkg>/…` |

`<virtualRoot>` is `/data/user/0/com.onebitmonochrome.blacksbbox/blackbox` (canonical; also
reachable as `/data/data/com.onebitmonochrome.blacksbbox/blackbox`), and `<externalVirtualRoot>`
is `/storage/emulated/0/Android/data/com.onebitmonochrome.blacksbbox/files/blackbox`. A
convenience symlink `<virtualRoot>/external` points at `<externalVirtualRoot>`.

Scopes: `data` (guest private data), `external` (`/sdcard`), `externalData`
(`/sdcard/Android/data/<pkg>`), `app` (installed APK directory, e.g. `base.apk`), `obb`.

Security: every path is normalized, symlinks are resolved, `..` escapes and symlinks pointing
outside the guest root are rejected.

| Method | Mutation | Params | Result |
|---|---|---|---|
| `fs.resolve` | no | path target params | `realPath`, `virtualPath`, `root`, `rel`, `exists`, `roots` |
| `fs.list` | no | target, `recursive?`, `maxDepth?`, `offset?`, `limit?` | `entries[]` (`name`, `rel`, `type`, `size`, `mtime`, `readable`, `writable`), `total`, `truncated` |
| `fs.stat` | no | target, `hash?` | type, size, times, permissions, optional `sha256` |
| `fs.read` | no | target, `offset?`, `length?` (≤ 1 MiB) | `data` (Base64), `bytesRead`, `size`, `eof` |
| `fs.write` | **yes** | target, `data` (Base64), `offset?`, `append?`, `truncate?`, `createParents?` | `bytesWritten`, `size` |
| `fs.mkdir` | **yes** | target | `created`, `existed` |
| `fs.rename` | **yes** | target, `to` (relative or virtual absolute), `toScope?`, `overwrite?` | `from`, `to`, real paths |
| `fs.delete` | **yes** | target, `recursive?` | `deleted` (guest roots themselves cannot be deleted) |
| `fs.transferWrite` | **yes** | `name`, `offset`, `data` (Base64), `finalize?` | `name`, `size`, `finalized` |
| `fs.transferRead` | no | `name`, `offset?`, `length?`, `part?` | Base64 `data`, `eof` |
| `fs.transferList` | no | – | staged transfers in `<debugDir>/transfers` |
| `fs.transferDelete` | **yes** | `name`, `part?` | `deleted` |
| `fs.push` | **yes** | target, `transfer`, `deleteTransfer?` | copies a staged transfer into the guest |
| `fs.pull` | no* | target, `name?` | copies a guest file into the transfers dir (`*` stages host-side only) |
| `fs.zipImport` | **yes** | target (directory), `transfer` or inline `data` (≤ 8 MiB), `stripComponents?`, `overwrite?` | `entries`, `bytesWritten` (zip-slip protected) |
| `fs.zipExport` | no* | target, `name?` | stages a zip of a file/directory as a transfer |
| `fs.watch` | no | target, `recursive?`, `timeoutMs?` (≤ 30 s), `intervalMs?` | `changed`, `events[]` (`path`, `change`: created/modified/deleted) |

Transfer names are `[A-Za-z0-9][A-Za-z0-9._-]{0,79}` without `..`; transfers are capped at 512 MiB.

`vrctl.py fs push/pull/zip-import/zip-export` and `fs cat` handle chunking automatically.

#### Where guest data is and can you see or modify it?

Guest data is stored as ordinary files owned by the host app (VirtualRoot). Whether it is
visible outside the control API depends on the scope:

| Guest sees | Real host path (target Android 8.1 device) | Visible in a file manager / PC / `adb shell`? | Modify via control API? |
|---|---|---|---|
| `/data/data/<pkg>` (private data, scope `data`) | `/data/data/com.onebitmonochrome.blacksbbox/blackbox/data/user/<userId>/<pkg>/` | **No** - it is inside VirtualRoot's private app sandbox; other apps, file managers and unrooted `adb shell` (`run-as` requires a debuggable host) get `Permission denied` | **Yes** - `fs.list`/`fs.stat`/`fs.read` (reads are allowed in read-only mode) and `fs.write`/`fs.mkdir`/`fs.rename`/`fs.delete`/`fs.push`/`fs.zipImport`/`fs.transferWrite` (writes require `readOnly=false`), plus the in-app **Control Console** |
| `/sdcard` and `/sdcard/Android/data/<pkg>` (scopes `external`, `externalData`) | `/storage/emulated/0/Android/data/com.onebitmonochrome.blacksbbox/files/blackbox/storage/emulated/<userId>/...` | **Yes** - real files on shared/external storage, browsable with a file manager, MTP/PC or `adb shell` (subject to normal Android storage permissions) | **Yes** - same `fs.*` methods, also when addressed by virtual path `/sdcard/...` |
| Installed APK (scope `app`) | `/data/user/0/com.onebitmonochrome.blacksbbox/blackbox/data/user/<userId>/<pkg>/` install tree | Not directly; remove-only through the bridge | Read/list, copy via `fs.pull`/`fs.zipExport`; mutation gated as above |

So: the internal `/data/data` tree is fully readable and writable **through VirtualRoot's control
API/Console** (the files are real, not a virtual filesystem), while the guest's external storage
is directly reachable from a file manager or PC. Control-API modification is on by default for
reads only; set `readOnly=false` via `config.set` (or Console) to allow filesystem mutations.
In-process memory writes additionally require `allowMemoryWrite=true` (`mem.write`, `memWrite`
patches); reads/scans are allowed while `readOnly=true`. Guest management mutations
(`guests.launch/stop/clearData/*User/clone`), hooks, patches, scripts, triggers and
`obs.events.clear` follow the same `readOnly` gate.

### Memory (`mem.*`)

Memory requests are executed **inside the target guest process** by the in-process debug agent
(driven through the file mailbox) so no root or ptrace is required. Target selection: `pid`, or
`package` (picks the main process) optionally with `userId` (selects a cloned instance) and
`process` (suffix such as `:BlockmanGo`).

| Method | Params | Result |
|---|---|---|
| `mem.maps` | target, `region?`/`filter?`, `perms?`, `all?`, `minSize?`, `offset?`, `limit?` | `maps[]` (`start`, `end`, `startHex`, `endHex`, `size`, `perms`, `readable`, `writable`, `executable`, `offset`, `dev`, `inode`, `path`), `total`, `hasMore` |
| `mem.read` | target, `addr`, `length?` (≤ 64 KiB), `live?` | `data` (hex), `bytesRead`, `source` (`live` or `scan_snapshot`), `snapshotAgeMs?`, `snapshotSessionId?`, `region` |
| `mem.scan` | target, `type`, `value`, `encoding?` (string), `region?`/`filter?`, `writableOnly?`, `includeSpecial?`, `start?`, `end?`, `alignment?`, `maxMatches?` (default 1 000 000, hard cap 5 000 000), `offset?`, `limit?` (≤ 2000) | `sessionId`, `total`, `matches[]` (`addr`, `addrHex`), `hasMore`, `complete`, `truncated`, `scannedBytes`, `scannedRegions`, `elapsedMs` |
| `mem.refine` | target, `sessionId`, `mode`, `value?`, `type?`, `offset?`, `limit?` | new `sessionId` with filtered matches (old session is replaced) |
| `mem.session` | target, `sessionId`, `offset?`, `limit?` | paginate an existing session without rescanning |
| `mem.close` | target, `sessionId` | `closed` |
| `mem.write` | target, `addr`, `guard` (hex of current bytes), `data` (hex) or `type` + `value`, `confirm: "CONFIRM_WRITE"` | `before`, `after`, `written`, `verified`, `region` |

Scan types: `byte` (int8), `word` (int16), `dword` (int32), `qword` (int64), `float`, `double`,
`string` (`encoding`: `utf8`, `utf16le`, `utf16be`), `hex` (arbitrary bytes, separator-insensitive).
Numeric values accept decimal or `0x` hex; floats accept decimal or `0x` bit patterns. Default
alignment equals the value size for numeric types (override with `alignment`).

Refine modes: `eq` / `ne` (compare against `value`), `increased` / `decreased` (vs. previous
observation), `greater` / `less` (vs. `value`), `changed` / `unchanged` (vs. previous bytes).

Memory writes require **all** of the following, otherwise they are rejected:

1. endpoint config `readOnly=false` and `allowMemoryWrite=true` (Control Console switches or `config.set`);
2. request carries `confirm: "CONFIRM_WRITE"`;
3. request carries `guard` equal to the bytes currently at `addr` (get them with `mem.read`);
4. the target range lies inside a single **writable** mapping;
5. the write is read back and verified (`verified: true`); a guard mismatch aborts the write.

Scan sessions live inside the guest process, keep at most 8 sessions per process (LRU), and are
lost if the process dies. `mem.scan` is CPU-bound in the guest process; pass `timeoutMs` for large
scans (HTTP call timeout must be at least as large).

`mem.scan` and `mem.read`/`mem.maps` all use the guest process's own address space. Because ART's
moving GC remaps (and can move or free) heap pages while a scan runs, every scanned chunk that
produced at least one match is snapshotted inside the guest (newest 32 MiB kept, 10 minute TTL).
`mem.read` automatically serves addresses covered by such a snapshot (`source: "scan_snapshot"`)
even if the live page has since been moved or made non-readable, so a scan hit can be passed
straight into `mem.read` to inspect the matched value and surrounding bytes. Pass `live: true`
(or `vrctl.py mem read --live`) to bypass snapshots and read current memory; `mem.write`,
`memValue` triggers and `memWrite` patches always read live memory, and a successful `mem.write`
drops overlapping snapshots so later reads observe the written bytes. Snapshot reads are capped
at the retained chunk boundary (up to ~1 MiB from the hit).

### Native hooks (`hooks.*`)

Hooks are installed by the in-process guest agent in the **target guest process** using Dobby
entry instrumentation. Target selection is the same as `mem.*` (`pid`, or `package` + optional
`process`). A hook counts calls at function entry and records the first four argument registers
of the most recent call; it never changes arguments or return values. Hooks live only as long as
the guest process (re-installing after a process restart is required), max 32 per process, and
inspection/discovery works in read-only mode while `hooks.install`, `hooks.uninstall` and
`hooks.clear` are rejected.

| Method | Params | Result |
|---|---|---|
| `hooks.install` | target, `symbol` + `library?` (default `libc.so`) or raw `address`, `name?` | **mutation** – `installed`, `reused`, `handle` (1-based, used by all hook calls), `name`, `symbol`, `library`, `address` |
| `hooks.list` | target | `hooks[]`, `count`, `maxHooks`, `totalHits` |
| `hooks.poll` | target, `handle?` | `hooks[]` with live `hits`, `lastArgs` (hex), `lastArgsDec`, `lastHitMs` (monotonic ms), `address`, `alive`; `totalHits` |
| `hooks.uninstall` | target, `handle` | **mutation** – `uninstalled`, `handle`, `name`, `symbol` |
| `hooks.clear` | target | **mutation** – `cleared` (uninstalls every hook in the process) |

Example: `hooks.install {"package":"com.example.game","symbol":"open","library":"libc.so"}`
returns `handle: 1`; `hooks.poll` then shows `hits > 0`, `lastArgs[0]` = path pointer, etc.
`library` must be a library loaded in the guest process (e.g. `libc.so`, `libart.so`, or the
game's own `.so`).

### Patch plugins (`patch.*`)

Patches are named JSON documents in `<debugDir>/patches/<name>.json`:

```json
{
  "name": "tune-config",
  "description": "example",
  "guest": "com.example.game",
  "ops": [
    {"type": "fsWrite", "path": "files/config.json", "text": "{\"god\":true}"},
    {"type": "fsDelete", "path": "files/old.dat"},
    {"type": "memWrite", "address": "0x7f0000000000", "value": "0a000000", "guard": "64000000",
     "package": "com.example.game", "process": ""}
  ]
}
```

Ops:

- `memWrite` – guarded, verified memory write through `mem.write` (so it also needs
  `allowMemoryWrite=true` and readOnly off). Requires `address`, hex `value` (or `data`) and hex
  `guard` of the same length; target via `pid` or `package`/`process` (falls back to the patch's
  `guest`).
- `fsWrite` – write UTF-8 `text` or Base64 `data` to a guest file (`target` or `path` +
  `package`/`scope`/`userId`). The previous content is backed up (files ≤ 2 MiB) for revert.
- `fsDelete` – delete a guest file or directory (`recursive?`); files ≤ 2 MiB are backed up,
  directory deletions are not revertible.

| Method | Params | Result |
|---|---|---|
| `patch.list` | – | `patches[]` (`name`, `description`, `guest`, `opCount`, `applied`, ...), `count` |
| `patch.get` | `name` | `patch` document and applied `state?` |
| `patch.save` | `name`, `ops[]`, `description?`, `guest?`, `userId?`, `overwrite?` | **mutation** – validates and stores a patch (max 64 ops) |
| `patch.delete` | `name` | **mutation** – deletes the patch and its state (does not revert) |
| `patch.apply` | `name` (or inline `ops[]`), `dryRun?`, `guest?`, `userId?` | **mutation** (unless `dryRun`) – applies ops in order; on failure earlier ops are recorded in state; `dryRun` only validates and reads current values |
| `patch.revert` | `name` | **mutation** – reverts recorded ops in reverse order, returns `ok`, `complete`, `results[]`; state is removed when everything reverted |
| `patch.status` | `name?` | applied state(s): `applied`, `state`/`applied[]` |

Applied writes are recorded in `<name>.state.json` (with original bytes for fs ops and `before`
bytes for memory ops). Applying the same patch again appends to the state so a single revert
unwinds all applications in reverse order. Memory reverts need the original process to still be
alive.

### Scripts (`script.*`)

Scripts are JSON documents in `<debugDir>/scripts/<name>.json`:

```json
{
  "steps": [
    {"op": "call", "method": "guests.get", "params": {"package": "com.example.game"}, "save": "g"},
    {"op": "log", "message": "state={{g.state}}"},
    {"op": "if", "left": "{{g.running}}", "cmp": "eq", "right": "true",
     "then": [{"op": "log", "message": "running on {{g.pids.0}}"}],
     "else": [{"op": "sleep", "ms": 500}]},
    {"op": "loop", "count": 3, "intervalMs": 100, "steps": [{"op": "log", "message": "tick"}]}
  ]
}
```

Step ops: `call` (`method`, `params?`, `save?`, `allowFail?`), `set` (`name`, `value`), `log`
(`message`), `sleep` (`ms`, ≤ 60 s per step), `if` (`left`, `cmp`, `right`, `then[]`, `else[]`),
`loop` (`count?` or `while?` + `maxIterations?`, `intervalMs?`, `steps[]`), `fail` (`message`).
Conditions: `eq`, `ne`, `gt`, `lt`, `ge`, `le`, `contains`, `startsWith`, `endsWith`, `exists`,
`truthy`. Strings may embed `{{name}}` or `{{name.path.to.value}}` (array indexes allowed); a
string that is exactly one expression keeps the variable's type.

Every `call` is dispatched through the same gated control dispatcher, so read-only mode and
memory-write switches apply to each step. Scripts may not call `config.set`, `script.run`,
`script.save`, `script.delete`, mutating `trigger.*` methods, or `obs.events.clear`.

| Method | Params | Result |
|---|---|---|
| `script.list` | – | `scripts[]` (`name`, `description`, `stepCount`, `updatedAt`, ...), `count` |
| `script.get` | `name` | script document |
| `script.save` | `name`, `steps[]`, `description?`, `overwrite?` | **mutation** – validates and stores |
| `script.delete` | `name` | **mutation** |
| `script.run` | `name` or inline `steps[]`, `vars?`, `dryRun?`, `full?`, `timeoutMs?` (default 120 s, max 300 s), `maxSteps?` (default 500, hard 5000) | `runId`, `ok`, `error`, `elapsedMs`, `stepsExecuted`, `steps[]` (per-step log), `vars` (large values truncated unless `full`) |
| `script.runs` | `limit?` (≤ 50) | recent run summaries (newest last) |

`dryRun: true` does not execute `call` steps; it records the method and substituted params.
`script.run` itself is allowed in read-only mode; only the individual mutating steps fail.

### Triggers (`trigger.*`)

Trigger definitions live in `<debugDir>/triggers/<name>.json` and are evaluated by a background
engine thread (`vr-trigger-engine`, ~500 ms tick) that runs while the control server is started.
Triggers fire actions on a worker thread; each action is a script run with extra variables
`{{trigger}}`, `{{guest}}`, `{{package}}`, `{{process}}` and `{{event.*}}` (condition payload).

```json
{
  "guest": "com.example.game",
  "enabled": true,
  "cooldownMs": 0,
  "oneShot": false,
  "maxRuns": 0,
  "when": {"type": "interval", "everyMs": 5000},
  "action": {"steps": [{"op": "log", "message": "{{trigger}} fired: {{event.type}}"}]}
}
```

Condition types (`when.type`):

| Type | Fields | Fires when |
|---|---|---|
| `interval` | `everyMs` (≥ 100) | every `everyMs` while the engine runs |
| `procStart` | guest, `process?` | a matching guest process appears |
| `procStop` | guest, `process?` | a matching guest process disappears |
| `pathExists` | `path` or `target{package,userId,scope,path}` | the path transitions from missing to existing |
| `fileChange` | `path` or `target{...}` | existence/size/mtime of the path changes |
| `memValue` | `address`, `type?` (`byte`/`word`/`dword`/`qword`/`float`/`double`), `value?` + `cmp?` (`eq` default), `process?`, `retrigger?` | without `value`: the bytes change; with `value`: the comparison goes false → true (or every tick with `retrigger=true`); reads via the guest agent every tick |
| `hookHit` | `handle?`, `process?` | the process's hook hit counter (total or one handle) increases; compare with `hooks.install` |

`action` is `{"script": "name"}` or `{"steps": [...]}` (inline script steps); optional `vars`
object seeds script variables. A trigger has `cooldownMs`, `oneShot`, `maxRuns` (0 = unlimited).
Process-based baselines, `memValue` comparisons and `hookHit` counters initialize on the first
observation, so the first tick only records a baseline.

| Method | Params | Result |
|---|---|---|
| `trigger.list` | – | `engineRunning`, `triggers[]` (`name`, `enabled`, `guest`, `process`, `whenType`, `runs`, `lastFiredAt`, `lastRunAt`, `lastOk`, `lastError`), `count` |
| `trigger.get` | `name` | brief fields + `def`, `lastResult` |
| `trigger.save` | `name`, `when`, `action`, `guest?`, `userId?`, `process?`, `enabled?`, `cooldownMs?`, `oneShot?`, `maxRuns?`, `vars?`, `overwrite?` | **mutation** – validates and stores |
| `trigger.delete` | `name` | **mutation** |
| `trigger.enable` | `name`, `enabled?` (default true) | **mutation** – enable/disable and reset runtime state |
| `trigger.reset` | `name` | **mutation** – clears baselines, counters and `runs` |
| `trigger.runs` | `name?`, `limit?` (≤ 100) | recent action runs (`time`, `trigger`, `guest`, `ok`, `error`, `elapsedMs`, `runId`, `steps`) |

### Observability (`obs.*`)

- `obs.events` `{limit? (≤ 1000), type?, guest?, since? (epoch ms)}` → newest matching events
  from `<debugDir>/vr-events.log` (`file`, `total`, `returned`, `events[]` with `time`, `type`,
  `guest`, `message` and extra fields). Event types include `rpc`, `script.save`, `script.run`,
  `script.log`, `trigger.save`, `trigger.fired`, `trigger.error`, `hook.install`,
  `hook.uninstall`, `hook.clear`, `patch.save`, `patch.apply`, `patch.revert`, `patch.error`,
  `guest.launch`, `guest.stop`, `guest.clearData`, `guest.createUser`, `guest.deleteUser`,
  `guest.clone`. The log rotates at 2 MiB (`vr-events.log.1`) and a bounded in-memory ring
  (500 events) is kept as fallback. `rpc` events are not emitted for `obs.*`, `log.*`, `ping`
  and `capabilities`.
- `obs.events.clear` → **mutation** – deletes the event file and clears the ring.
- `obs.metrics` → `time`, `uptimeMs`, `pid`, `threads`, `rssKb`, `vmSizeKb`, `procThreads`,
  `counters{}` (e.g. `rpc.calls`, `rpc.errors`, `rpc.readOnlyRejected`, `scripts.runs`,
  `scripts.errors`, `triggers.fired`, `triggers.errors`, `hooks.installed`,
  `hooks.uninstalled`, `guests.launched`, `guests.stopped`, `guests.clearedData`,
  `guests.usersCreated`, `guests.usersDeleted`, `guests.cloned`), `guestProcesses`,
  `guestsRunning`, `readOnly`, `allowMemoryWrite`, `controlEnabled`, `triggerEngineRunning`,
  `eventRingSize`, `eventsFile`, `eventsFileBytes`.
- `obs.guest` `{package?}` → running guest processes with `/proc/<pid>/status` fields (`rssKb`,
  `vmSizeKb`, `threads`, `state`) and `heartbeatAgeMs`.

### Audit log (`log.*`)

- `log.tail` `{limit?}` → newline-delimited JSON entries (`time`, `method`, `summary`, `ok`,
  `error?`, `remote`, `elapsedMs`) from `<files>/vr-debug/control-access.log` (2 MiB rotation).
- `log.clear` → truncates the log.

---

## 4. Limits & defaults

| Item | Limit |
|---|---|
| HTTP body | 32 MiB |
| `fs.read` chunk | 1 MiB (use transfers for larger files) |
| `fs.transfer*` / push / pull / zip size | 512 MiB |
| inline `fs.zipImport` | 8 MiB (use a transfer above that) |
| `fs.list` max entries | 20 000 |
| `fs.watch` timeout | 30 s |
| `mem.read` ≤ 64 KiB, `mem.write` ≤ 4 KiB |
| `mem.scan` matches | 1 000 000 default, 5 000 000 hard cap |
| `mem.scan` read-back snapshots | 32 MiB newest chunks, 10 minute TTL, per guest process |
| `mem.maps` page size | ≤ 5000 |
| guest memory timeout | 10 s (maps/read/session), 60–120 s (scan/refine), 300 s cap |
| `hooks.*` | 32 hooks per guest process, hook timeout 10 s (60 s cap) |
| `patch.*` | 64 ops per patch, fs backup ≤ 2 MiB per file, patch file ≤ 512 KiB |
| `script.*` | 500 steps default / 5000 hard, nesting depth 8 (validation) / 12 (run), timeout 120 s default / 300 s max, `sleep` ≤ 60 s per step, 50 recent runs, script file ≤ 512 KiB |
| `trigger.*` | engine tick 500 ms, `everyMs` ≥ 100, ≤ 100 recent action runs, condition mailbox timeout 2.5 s |
| `obs.*` | 1000 events per call, 2 MiB event log rotation, 500-event ring |
| guest management | `userId` 1-999 for virtual users, launch timeout 20 s (heartbeat wait up to 8 s), stop waits for ~1.2 s of quiet after signalling (up to 16 rounds, including not-yet-registered `<host>:p<N>` respawns whose `bpid` belonged to the guest) |

## 5. Security notes

- The HTTP listener binds to `127.0.0.1` by default. Binding `0.0.0.0` exposes it to the LAN;
  every request still requires the token, but consider the risk before enabling it.
- `readOnly=true` and `allowMemoryWrite=false` are the defaults. Keep them unless you need
  writes; memory writes can crash the guest process.
- Rotate the token if it leaks (`Control Console` → *Rotate token* or `config.set {"rotateToken":true}`).
- Guest roots are confined: the bridge never serves arbitrary host paths, only the selected
  guest's virtual roots; traversal and escaping symlinks are rejected.
- `fs.pull`, `fs.zipExport`, `fs.transfer*` stage data inside the host app's private storage
  (`<files>/vr-debug/transfers`); delete transfers when done.
- Scripts cannot escalate privileges: `config.set`, recursive `script.run`, mutating
  `trigger.*` and `obs.events.clear` are rejected inside step `call`s, and every other step call
  still passes the read-only and memory-write gates. Triggers run actions through the same
  path. Neither scripts nor triggers can enable writes by themselves.
- Native hooks are process-local and instrumentation-only (counting + register snapshots);
  installing a hook on a hot function slows the guest down slightly. `hooks.*` mutating calls
  are blocked in read-only mode.
- Patch state files (including backed-up file contents and `before` memory bytes) are stored in
  `<files>/vr-debug/patches`; delete the patch or revert it to remove them. `patch.delete` does
  not revert an applied patch.
- `guests.clearData`, `guests.deleteUser` and `guests.clone` mutate guest storage through the
  same virtual-root confinement as BlackBox; `guests.clearData` refuses to run while the guest
  has live processes. `guests.deleteUser` refuses user `0`.
