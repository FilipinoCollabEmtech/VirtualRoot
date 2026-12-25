# VirtualRoot Control API (v1)

VirtualRoot exposes a stable, versioned JSON-RPC 2.0 control surface that runs inside the host
app. It gives you container-level ("root-like", no real root) access to installed guest apps:

- **Guest registry & process discovery** – packages, virtual ids, real host-readable data /
  external roots, running processes (main, `:BlockmanGo`, `:ipc`, ...), `/proc/<pid>/cmdline` and
  uncapped `/proc/<pid>/maps`.
- **Guest filesystem bridge** – list / stat / read / write / mkdir / rename / delete, chunked
  push & pull, zip import/export, path resolution and change watching on every guest's data and
  external directories.
- **Memory access (read-first)** – region listing, chunked reads, value scans (byte, word, dword,
  qword, float, double, string, hex), refinement, paginated results, and guarded + verified
  writes behind three independent switches.

Fake-root spoofing (uid 0, fake `su`, libc identity hooks) was **removed**: guest processes see
the real host uid, which keeps WebView and other security-sensitive components working.

> Status: API version 1 implements priorities 1–4 of the roadmap (control API, guest registry,
> filesystem bridge, memory read/scan/refine/write). Plugin hooks, scripting/triggers and
> multi-instance management are not implemented yet; `GET /capabilities` reports them as `false`
> under `features`.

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
| `readOnly` | `true` | Rejects every mutating method (fs writes, mkdir, rename, delete, push, zip import, transfer write/delete, memory write) |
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
| `proc.info` | `pid` | one process (live `/proc` cmdline) |
| `proc.cmdline` | `pid` | `pid`, `cmdline` |
| `proc.maps` | `pid`, `region?`, `perms?`, `offset?`, `limit?` (0 = uncapped) | full `/proc/<pid>/maps` entries |

Guest object fields: `package`, `label`, `userId`, `uid`, `versionName`, `versionCode`, `apkPath`,
`apkExists`, `dataRoot`, `dataRootExists`, `externalDataRoot`, `externalRoot`, `deDataRoot`,
`virtualDataPath`, `virtualExternalDataPath`, `roots` (all scope roots), `processes[]`, `pids[]`,
`running`, `state` (`running` / `stopped`).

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

### Memory (`mem.*`)

Memory requests are executed **inside the target guest process** by the in-process debug agent
(driven through the file mailbox) so no root or ptrace is required. Target selection: `pid`, or
`package` (picks the main process) optionally with `process` (suffix such as `:BlockmanGo`).

| Method | Params | Result |
|---|---|---|
| `mem.maps` | target, `region?`/`filter?`, `perms?`, `all?`, `minSize?`, `offset?`, `limit?` | `maps[]` (`start`, `end`, `startHex`, `endHex`, `size`, `perms`, `readable`, `writable`, `executable`, `offset`, `dev`, `inode`, `path`), `total`, `hasMore` |
| `mem.read` | target, `addr`, `length?` (≤ 64 KiB) | `data` (hex), `bytesRead`, `region` |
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
| `mem.maps` page size | ≤ 5000 |
| guest memory timeout | 10 s (maps/read/session), 60–120 s (scan/refine), 300 s cap |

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
