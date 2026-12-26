#!/usr/bin/env python3
"""vrctl - command line client for the VirtualRoot control API.

Talks JSON-RPC 2.0 over HTTP (stdlib only). The API listens on 127.0.0.1:8765 inside the
device by default; forward it to your computer with:

    adb forward tcp:8765 tcp:8765

and pass the token shown in VirtualRoot -> overflow menu -> Control Console:

    vrctl.py --token <token> capabilities

The token can also come from the VR_TOKEN environment variable or from a file named by
VR_TOKEN_FILE (default ~/.vrctl-token).

Examples:
    vrctl.py guests
    vrctl.py fs ls com.sandboxol.indiegame.bedwar --recursive
    vrctl.py fs cat com.bedwars.patcher.bedwars_patcher /data/data/com.bedwars.patcher.bedwars_patcher/files/config.json
    vrctl.py fs pull com.sandboxol.indiegame.bedwar /sdcard/Download/SandboxOL/Blockman/map/res.pack --out res.pack
    vrctl.py fs push com.bedwars.patcher.bedwars_patcher ./mod.so /data/data/com.bedwars.patcher.bedwars_patcher/files/mod.so
    vrctl.py processes --package com.sandboxol.indiegame.bedwar
    vrctl.py mem maps 1234 --region libil2cpp
    vrctl.py mem scan 1234 --type dword --value 1000 --writable-only
    vrctl.py mem refine 1234 <sessionId> --mode decreased
    vrctl.py mem read 1234 0x7f0000000000 --length 256
    vrctl.py mem write 1234 0x7f0000000000 --guard 64000000 --hex 0a000000 --confirm
"""

import argparse
import base64
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

DEFAULT_URL = "http://127.0.0.1:8765"
DEFAULT_CHUNK = 512 * 1024


class RpcError(Exception):
    def __init__(self, code, message):
        super().__init__(message)
        self.code = code
        self.message = message


class Client:
    def __init__(self, url, token, timeout=30.0):
        self.url = url.rstrip("/")
        self.token = token or ""
        self.timeout = timeout
        self._id = 0

    def _headers(self, has_body):
        h = {"Authorization": "Bearer " + self.token, "Accept": "application/json"}
        if has_body:
            h["Content-Type"] = "application/json; charset=utf-8"
        return h

    def call(self, method, params=None, timeout=None):
        self._id += 1
        payload = {"jsonrpc": "2.0", "id": self._id, "method": method, "params": params or {}}
        body = json.dumps(payload).encode("utf-8")
        req = urllib.request.Request(self.url + "/rpc", data=body, headers=self._headers(True), method="POST")
        t = timeout if timeout is not None else self.timeout
        try:
            with urllib.request.urlopen(req, timeout=t) as resp:
                data = json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as e:
            raw = e.read().decode("utf-8", "replace")
            raise RpcError(e.code, "HTTP %d: %s" % (e.code, raw))
        except urllib.error.URLError as e:
            raise RpcError(-1, "cannot reach %s (%s). Is VirtualRoot running and 'adb forward tcp:8765 tcp:8765' active?"
                           % (self.url, e.reason))
        if "error" in data and data["error"] is not None:
            err = data["error"]
            raise RpcError(err.get("code", -1), err.get("message", "unknown error"))
        return data.get("result", {})

    def capabilities(self):
        req = urllib.request.Request(self.url + "/capabilities", headers=self._headers(False), method="GET")
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                return json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as e:
            raw = e.read().decode("utf-8", "replace")
            raise RpcError(e.code, "HTTP %d: %s" % (e.code, raw))
        except urllib.error.URLError as e:
            raise RpcError(-1, "cannot reach %s (%s). Start VirtualRoot and run 'adb forward tcp:8765 tcp:8765'."
                           % (self.url, e.reason))


# ---------------------------------------------------------------------------------------------
# Output helpers
# ---------------------------------------------------------------------------------------------

def emit(obj, as_json=False):
    if as_json:
        print(json.dumps(obj, indent=2, sort_keys=False))
        return
    print(json.dumps(obj, indent=2, sort_keys=False))


def human_size(n):
    try:
        n = float(n)
    except Exception:
        return str(n)
    for unit in ("B", "KB", "MB", "GB"):
        if abs(n) < 1024.0 or unit == "GB":
            return ("%d %s" % (n, unit)) if unit == "B" else ("%.1f %s" % (n, unit))
        n /= 1024.0
    return str(n)


def scope_params(args, path):
    p = {"path": path}
    if getattr(args, "package", None):
        p["package"] = args.package
    if getattr(args, "user", None) is not None:
        p["userId"] = args.user
    if getattr(args, "scope", None):
        p["scope"] = args.scope
    return p


def target_params(args):
    p = {}
    if getattr(args, "pid", None):
        p["pid"] = args.pid
    if getattr(args, "package", None):
        p["package"] = args.package
    if getattr(args, "process", None):
        p["process"] = args.process
    return p


# ---------------------------------------------------------------------------------------------
# Commands
# ---------------------------------------------------------------------------------------------

def cmd_capabilities(client, args):
    caps = client.capabilities()
    if args.json:
        emit(caps, True)
        return
    print("VirtualRoot control API v%s (%s)" % (caps.get("apiVersion"), caps.get("name")))
    print("endpoint: %s/rpc" % client.url)
    c = caps.get("config", {})
    print("config: enabled=%s readOnly=%s allowMemoryWrite=%s socket=%s" % (
        c.get("enabled"), c.get("readOnly"), c.get("allowMemoryWrite"), c.get("socketEnabled")))
    print("features: " + ", ".join(k for k, v in sorted(caps.get("features", {}).items()) if v))
    layout = caps.get("layout", {})
    for key in ("virtualRoot", "externalVirtualRoot", "debugDir", "transfersDir"):
        print("%s: %s" % (key, layout.get(key, "")))
    transports = caps.get("transports", {})
    print("socket: %s (%s)" % (transports.get("socketName"), transports.get("socketAddress")))
    print("guests:")
    for g in caps.get("guests", []):
        print("  %-45s %-8s pids=%s" % (g.get("package"), g.get("state"), g.get("pids")))
        print("      data: %s" % g.get("dataRoot"))
        print("      ext : %s" % g.get("externalDataRoot"))


def cmd_guests(client, args):
    sub = getattr(args, "guests_cmd", None)
    user = getattr(args, "user", None)
    if sub in (None, "list"):
        res = client.call("guests.list", {"userId": user} if user is not None else {})
        emit(res, args.json)
        return
    if sub == "launch":
        p = {"package": args.package}
        if user is not None:
            p["userId"] = user
        emit(client.call("guests.launch", p, timeout=40), args.json)
        return
    if sub == "stop":
        p = {"package": args.package}
        if user is not None:
            p["userId"] = user
        if args.process:
            p["process"] = args.process
        emit(client.call("guests.stop", p, timeout=40), args.json)
        return
    if sub == "clear-data":
        p = {"package": args.package, "scope": args.scope}
        if user is not None:
            p["userId"] = user
        emit(client.call("guests.clearData", p, timeout=60), args.json)
        return
    if sub == "users":
        emit(client.call("guests.users"), args.json)
        return
    if sub == "create-user":
        emit(client.call("guests.createUser", {"userId": args.user_id}), args.json)
        return
    if sub == "delete-user":
        emit(client.call("guests.deleteUser", {"userId": args.user_id}), args.json)
        return
    if sub == "clone":
        p = {"package": args.package, "toUserId": args.to}
        if args.from_user is not None:
            p["fromUserId"] = args.from_user
        emit(client.call("guests.clone", p, timeout=180), args.json)
        return
    raise RpcError(-1, "unknown guests subcommand: %s" % sub)


def cmd_guest(client, args):
    params = {"package": args.package}
    if args.user is not None:
        params["userId"] = args.user
    emit(client.call("guests.get", params), args.json)


def cmd_processes(client, args):
    params = {}
    if args.package:
        params["package"] = args.package
    if args.user is not None:
        params["userId"] = args.user
    res = client.call("guests.processes", params)
    if args.json:
        emit(res, True)
        return
    procs = res.get("processes", [])
    if not procs:
        print("no running guest processes")
        return
    for p in procs:
        print("pid=%-6s bpid=%-5s pkg=%-40s proc=%-30s user=%s source=%s" % (
            p.get("pid"), p.get("bpid"), p.get("guestPackage"), p.get("guestProcess"),
            p.get("userId"), p.get("source")))
        if p.get("cmdline"):
            print("    cmdline: %s" % p.get("cmdline"))


def cmd_proc(client, args):
    if args.proc_cmd == "info":
        emit(client.call("proc.info", {"pid": args.pid}), args.json)
    elif args.proc_cmd == "cmdline":
        emit(client.call("proc.cmdline", {"pid": args.pid}), args.json)
    elif args.proc_cmd == "maps":
        params = {"pid": args.pid}
        if args.region:
            params["region"] = args.region
        if args.perms:
            params["perms"] = args.perms
        if args.limit:
            params["limit"] = args.limit
        if args.offset:
            params["offset"] = args.offset
        res = client.call("proc.maps", params)
        if args.json:
            emit(res, True)
            return
        for m in res.get("maps", []):
            print("%s-%s %s %s %s %8s %s" % (
                m.get("startHex"), m.get("endHex"), m.get("perms"), m.get("offset"),
                m.get("dev"), m.get("size"), m.get("path")))
        print("total=%s returned=%s" % (res.get("total"), res.get("returned")))


def cmd_fs(client, args):
    sub = args.fs_cmd
    if sub == "resolve":
        res = client.call("fs.resolve", scope_params(args, args.path))
        print(json.dumps(res, indent=2))
    elif sub == "ls":
        p = scope_params(args, args.path or "")
        p["recursive"] = bool(args.recursive)
        p["limit"] = args.limit
        p["offset"] = args.offset
        if args.recursive:
            p["maxDepth"] = args.max_depth
        res = client.call("fs.list", p)
        if args.json:
            emit(res, True)
            return
        print("real: %s" % res.get("realPath"))
        for e in res.get("entries", []):
            print("%s %8s  %s%s" % ("d" if e.get("type") == "dir" else ("l" if e.get("type") == "symlink" else "-"),
                                    human_size(e.get("size", 0)), e.get("rel"),
                                    "/" if e.get("type") == "dir" else ""))
        print("total=%s shown=%s truncated=%s" % (res.get("total"), len(res.get("entries", [])), res.get("truncated")))
    elif sub == "stat":
        p = scope_params(args, args.path)
        p["hash"] = bool(args.hash)
        res = client.call("fs.stat", p)
        if args.json:
            emit(res, True)
            return
        for k, v in res.items():
            if k == "roots":
                continue
            print("%s: %s" % (k, v))
    elif sub == "cat":
        p = scope_params(args, args.path)
        p["offset"] = args.offset
        remaining = args.length if args.length else -1
        out = open(args.out, "wb") if args.out else None
        try:
            while True:
                want = 1024 * 1024 if remaining < 0 else min(remaining, 1024 * 1024)
                if want <= 0:
                    break
                p["length"] = want
                res = client.call("fs.read", p)
                chunk = base64.b64decode(res.get("data", ""))
                if chunk:
                    if out:
                        out.write(chunk)
                    else:
                        sys.stdout.buffer.write(chunk)
                got = res.get("bytesRead", 0)
                p["offset"] += got
                if remaining >= 0:
                    remaining -= got
                if res.get("eof") or not chunk or got <= 0:
                    break
        finally:
            if out:
                out.close()
        if not args.out:
            sys.stdout.buffer.flush()
    elif sub == "mkdir":
        emit(client.call("fs.mkdir", scope_params(args, args.path)))
    elif sub == "rm":
        p = scope_params(args, args.path)
        p["recursive"] = bool(args.recursive)
        emit(client.call("fs.delete", p))
    elif sub == "mv":
        p = scope_params(args, args.path)
        p["to"] = args.to
        if args.to_scope:
            p["toScope"] = args.to_scope
        emit(client.call("fs.rename", p))
    elif sub == "write":
        p = scope_params(args, args.path)
        data = args.text.encode("utf-8") if args.text is not None else sys.stdin.buffer.read()
        p["data"] = base64.b64encode(data).decode("ascii")
        p["append"] = bool(args.append)
        emit(client.call("fs.write", p))
    elif sub == "push":
        push_file(client, args)
    elif sub == "pull":
        pull_file(client, args)
    elif sub == "zip-import":
        zip_import(client, args)
    elif sub == "zip-export":
        zip_export(client, args)
    elif sub == "transfers":
        emit(client.call("fs.transferList", {}), args.json)


def push_file(client, args):
    name = "push-%d.bin" % int(time.time() * 1000)
    offset = 0
    total = os.path.getsize(args.local)
    chunk_size = args.chunk_size
    with open(args.local, "rb") as f:
        while True:
            chunk = f.read(chunk_size)
            if not chunk:
                break
            last = offset + len(chunk) >= total
            client.call("fs.transferWrite", {
                "name": name, "offset": offset,
                "data": base64.b64encode(chunk).decode("ascii"), "finalize": last,
            }, timeout=60)
            offset += len(chunk)
    p = scope_params(args, args.path)
    p["transfer"] = name
    p["deleteTransfer"] = True
    res = client.call("fs.push", p, timeout=120)
    print(json.dumps(res, indent=2))


def pull_file(client, args):
    p = scope_params(args, args.path)
    res = client.call("fs.pull", p, timeout=120)
    name = res["name"]
    out_path = args.out or os.path.basename(args.path.rstrip("/"))
    offset = 0
    with open(out_path, "wb") as f:
        while True:
            r = client.call("fs.transferRead", {"name": name, "offset": offset, "length": args.chunk_size}, timeout=60)
            chunk = base64.b64decode(r.get("data", ""))
            if chunk:
                f.write(chunk)
            offset += r.get("bytesRead", 0)
            if r.get("eof") or not chunk:
                break
    client.call("fs.transferDelete", {"name": name})
    print("saved %s (%s bytes) from %s" % (out_path, offset, res.get("sourceReal")))


def zip_import(client, args):
    name = "zip-%d.zip" % int(time.time() * 1000)
    offset = 0
    total = os.path.getsize(args.local)
    chunk_size = args.chunk_size
    with open(args.local, "rb") as f:
        while True:
            chunk = f.read(chunk_size)
            if not chunk:
                break
            last = offset + len(chunk) >= total
            client.call("fs.transferWrite", {
                "name": name, "offset": offset,
                "data": base64.b64encode(chunk).decode("ascii"), "finalize": last,
            }, timeout=60)
            offset += len(chunk)
    p = scope_params(args, args.path or "")
    p["transfer"] = name
    p["stripComponents"] = args.strip_components
    p["overwrite"] = not args.no_overwrite
    res = client.call("fs.zipImport", p, timeout=600)
    if args.keep_transfer:
        res["keptTransfer"] = name
    else:
        client.call("fs.transferDelete", {"name": name})
    print(json.dumps(res, indent=2))


def zip_export(client, args):
    p = scope_params(args, args.path)
    p["name"] = "export-%d.zip" % int(time.time() * 1000)
    res = client.call("fs.zipExport", p, timeout=600)
    name = res["name"]
    out_path = args.out or os.path.basename(args.path.rstrip("/")) + ".zip"
    offset = 0
    with open(out_path, "wb") as f:
        while True:
            r = client.call("fs.transferRead", {"name": name, "offset": offset, "length": args.chunk_size}, timeout=60)
            chunk = base64.b64decode(r.get("data", ""))
            if chunk:
                f.write(chunk)
            offset += r.get("bytesRead", 0)
            if r.get("eof") or not chunk:
                break
    client.call("fs.transferDelete", {"name": name})
    print("saved %s (%s bytes, %s entries)" % (out_path, offset, res.get("entries")))


def parse_addr(value):
    if isinstance(value, int):
        return value
    return int(str(value).strip(), 0)


def mem_common_params(args):
    p = target_params(args)
    for attr in ("region", "start", "end"):
        v = getattr(args, attr, None)
        if v is not None:
            p[attr] = parse_addr(v) if attr in ("start", "end") else v
    return p


def cmd_mem(client, args):
    sub = args.mem_cmd
    timeout = getattr(args, "timeout", None)
    if sub == "maps":
        p = mem_common_params(args)
        for attr in ("perms", "offset", "limit"):
            v = getattr(args, attr, None)
            if v is not None:
                p[attr] = v
        if args.all:
            p["all"] = True
        if args.min_size:
            p["minSize"] = parse_addr(args.min_size)
        res = client.call("mem.maps", p, timeout=(timeout or 30000) / 1000.0)
        if args.json:
            emit(res, True)
            return
        for m in res.get("maps", []):
            print("%s-%s %s %8s %s" % (m.get("startHex"), m.get("endHex"), m.get("perms"),
                                       human_size(m.get("size", 0)), m.get("path")))
        print("total=%s returned=%s hasMore=%s pid=%s" % (res.get("total"), res.get("returned"),
                                                           res.get("hasMore"), res.get("pid")))
        return
    if sub == "read":
        p = target_params(args)
        p["addr"] = parse_addr(args.addr)
        p["length"] = args.length
        if getattr(args, "live", False):
            p["live"] = True
        res = client.call("mem.read", p, timeout=(timeout or 30000) / 1000.0)
        data = bytes.fromhex(res.get("data", ""))
        if args.out:
            with open(args.out, "wb") as f:
                f.write(data)
            print("saved %d bytes to %s" % (len(data), args.out))
        elif args.hex:
            print(res.get("data", ""))
        else:
            if args.json:
                emit(res, True)
            else:
                sys.stdout.buffer.write(data)
                sys.stdout.buffer.flush()
        return
    if sub == "scan":
        p = mem_common_params(args)
        p["type"] = args.type
        p["value"] = args.value
        if args.encoding:
            p["encoding"] = args.encoding
        if args.writable_only:
            p["writableOnly"] = True
        if args.include_special:
            p["includeSpecial"] = True
        if args.max_matches:
            p["maxMatches"] = args.max_matches
        if args.alignment:
            p["alignment"] = args.alignment
        if args.limit:
            p["limit"] = args.limit
        if args.offset:
            p["offset"] = args.offset
        if timeout:
            p["timeoutMs"] = timeout
        res = client.call("mem.scan", p, timeout=(timeout or 180000) / 1000.0)
        print_mem_page(res, args)
        return
    if sub == "refine":
        p = target_params(args)
        p["sessionId"] = args.session
        p["mode"] = args.mode
        if args.value is not None:
            p["value"] = args.value
        if args.type:
            p["type"] = args.type
        if args.limit:
            p["limit"] = args.limit
        if args.offset:
            p["offset"] = args.offset
        if timeout:
            p["timeoutMs"] = timeout
        res = client.call("mem.refine", p, timeout=(timeout or 120000) / 1000.0)
        print_mem_page(res, args)
        return
    if sub == "session":
        p = target_params(args)
        p["sessionId"] = args.session
        if args.limit:
            p["limit"] = args.limit
        if args.offset:
            p["offset"] = args.offset
        res = client.call("mem.session", p, timeout=(timeout or 30000) / 1000.0)
        print_mem_page(res, args)
        return
    if sub == "close":
        p = target_params(args)
        p["sessionId"] = args.session
        emit(client.call("mem.close", p), args.json)
        return
    if sub == "write":
        if not args.confirm:
            raise RpcError(-1, "refusing to write without --confirm (and guard bytes with --guard)")
        p = target_params(args)
        p["addr"] = parse_addr(args.addr)
        p["guard"] = args.guard
        p["confirm"] = "CONFIRM_WRITE"
        if args.hex is not None:
            p["data"] = args.hex
        else:
            p["type"] = args.type
            p["value"] = args.value
        res = client.call("mem.write", p, timeout=(timeout or 30000) / 1000.0)
        emit(res, args.json)
        return
    if sub == "wait":
        # Poll an address until its bytes equal --expect (hex) or timeout expires.
        p = target_params(args)
        p["addr"] = parse_addr(args.addr)
        p["length"] = args.length
        p["live"] = True
        deadline = time.time() + (args.wait_timeout / 1000.0)
        while True:
            res = client.call("mem.read", p)
            if res.get("data", "").lower() == args.expect.lower():
                print("matched after reading %s" % res.get("data"))
                return
            if time.time() >= deadline:
                print("timeout: last=%s expected=%s" % (res.get("data"), args.expect))
                sys.exit(2)
            time.sleep(args.interval / 1000.0)


def print_mem_page(res, args):
    if getattr(args, "json", False):
        emit(res, True)
        return
    for m in res.get("matches", []):
        print(m.get("addrHex"))
    print("sessionId=%s type=%s value=%s total=%s returned=%s hasMore=%s complete=%s truncated=%s elapsedMs=%s" % (
        res.get("sessionId"), res.get("type"), res.get("value"), res.get("total"), res.get("returned"),
        res.get("hasMore"), res.get("complete"), res.get("truncated"), res.get("elapsedMs")))


def cmd_config(client, args):
    if args.config_cmd == "get":
        emit(client.call("config.get"), args.json)
        return
    p = {}
    if args.enable:
        p["enabled"] = True
    if args.disable:
        p["enabled"] = False
    if args.readonly:
        p["readOnly"] = True
    if args.writable:
        p["readOnly"] = False
    if args.allow_memory_write:
        p["allowMemoryWrite"] = True
    if args.deny_memory_write:
        p["allowMemoryWrite"] = False
    if args.port is not None:
        p["port"] = args.port
    if args.bind is not None:
        p["bind"] = args.bind
    if args.rotate_token:
        p["rotateToken"] = True
    if args.new_token is not None:
        p["token"] = args.new_token
    if args.socket_enabled:
        p["socketEnabled"] = True
    if args.socket_disabled:
        p["socketEnabled"] = False
    emit(client.call("config.set", p))


def cmd_log(client, args):
    if args.clear:
        emit(client.call("log.clear"))
        return
    emit(client.call("log.tail", {"limit": args.limit}), args.json)


def load_json_arg(value):
    if value is None:
        raise RpcError(-32602, "JSON argument is required")
    text = value
    if value.startswith("@"):
        with open(value[1:], "r", encoding="utf-8") as f:
            text = f.read()
    try:
        return json.loads(text)
    except Exception as e:
        raise RpcError(-32602, "invalid JSON: %s" % e)


def cmd_hooks(client, args):
    sub = args.hooks_cmd
    p = target_params(args)
    if getattr(args, "timeout", None):
        p["timeoutMs"] = args.timeout
    if sub == "list":
        emit(client.call("hooks.list", p), args.json)
        return
    if sub == "poll":
        if args.handle:
            p["handle"] = args.handle
        emit(client.call("hooks.poll", p), args.json)
        return
    if sub == "install":
        if args.symbol:
            p["symbol"] = args.symbol
        if args.library:
            p["library"] = args.library
        if args.name:
            p["name"] = args.name
        if args.address:
            p["address"] = args.address
        if not args.symbol and not args.address:
            raise RpcError(-32602, "hooks install requires --symbol (or --address)")
        emit(client.call("hooks.install", p), args.json)
        return
    if sub == "uninstall":
        if args.handle is None:
            raise RpcError(-32602, "hooks uninstall requires --handle")
        p["handle"] = args.handle
        emit(client.call("hooks.uninstall", p), args.json)
        return
    if sub == "clear":
        emit(client.call("hooks.clear", p), args.json)
        return


def cmd_patch(client, args):
    sub = args.patch_cmd
    if sub == "list":
        emit(client.call("patch.list"), args.json)
        return
    if sub == "status":
        p = {}
        if args.name:
            p["name"] = args.name
        emit(client.call("patch.status", p), args.json)
        return
    if sub == "get":
        emit(client.call("patch.get", {"name": args.name}), args.json)
        return
    if sub == "delete":
        emit(client.call("patch.delete", {"name": args.name}), args.json)
        return
    if sub == "save":
        doc = load_json_arg(args.doc)
        if not isinstance(doc, dict):
            raise RpcError(-32602, "patch document must be a JSON object")
        doc = dict(doc)
        doc["name"] = args.name
        if args.description is not None:
            doc["description"] = args.description
        if args.guest:
            doc["guest"] = args.guest
        emit(client.call("patch.save", doc), args.json)
        return
    if sub == "apply":
        p = {"dryRun": bool(args.dry_run)}
        if args.name:
            p["name"] = args.name
        if args.guest:
            p["guest"] = args.guest
        if args.user is not None:
            p["userId"] = args.user
        if args.ops:
            ops = load_json_arg(args.ops)
            if isinstance(ops, dict):
                ops = ops.get("ops")
            p["ops"] = ops
        if not args.name and not args.ops:
            raise RpcError(-32602, "patch apply requires a name or --ops '@file.json'")
        emit(client.call("patch.apply", p, timeout=args.timeout), args.json)
        return
    if sub == "revert":
        emit(client.call("patch.revert", {"name": args.name}, timeout=args.timeout), args.json)
        return


def cmd_script(client, args):
    sub = args.script_cmd
    if sub == "list":
        emit(client.call("script.list"), args.json)
        return
    if sub == "get":
        emit(client.call("script.get", {"name": args.name}), args.json)
        return
    if sub == "runs":
        emit(client.call("script.runs", {"limit": args.limit}), args.json)
        return
    if sub == "delete":
        emit(client.call("script.delete", {"name": args.name}), args.json)
        return
    if sub == "save":
        doc = load_json_arg(args.doc)
        if not isinstance(doc, dict):
            raise RpcError(-32602, "script document must be a JSON object")
        doc = dict(doc)
        doc["name"] = args.name
        if args.description is not None:
            doc["description"] = args.description
        emit(client.call("script.save", doc), args.json)
        return
    if sub == "run":
        p = {"dryRun": bool(args.dry_run), "full": bool(args.full)}
        if args.name:
            p["name"] = args.name
        if args.steps:
            steps = load_json_arg(args.steps)
            if isinstance(steps, dict):
                steps = steps.get("steps")
            p["steps"] = steps
        if args.vars:
            p["vars"] = load_json_arg(args.vars)
        if args.timeout:
            p["timeoutMs"] = args.timeout
        if args.max_steps:
            p["maxSteps"] = args.max_steps
        if not args.name and not args.steps:
            raise RpcError(-32602, "script run requires a name or --steps '@file.json'")
        emit(client.call("script.run", p, timeout=(args.timeout or 120000) / 1000.0 + 15), args.json)
        return


def cmd_trigger(client, args):
    sub = args.trigger_cmd
    if sub == "list":
        emit(client.call("trigger.list"), args.json)
        return
    if sub == "get":
        emit(client.call("trigger.get", {"name": args.name}), args.json)
        return
    if sub == "delete":
        emit(client.call("trigger.delete", {"name": args.name}), args.json)
        return
    if sub == "runs":
        p = {"limit": args.limit}
        if args.name:
            p["name"] = args.name
        emit(client.call("trigger.runs", p), args.json)
        return
    if sub == "reset":
        emit(client.call("trigger.reset", {"name": args.name}), args.json)
        return
    if sub in ("enable", "disable"):
        emit(client.call("trigger.enable", {"name": args.name, "enabled": sub == "enable"}), args.json)
        return
    if sub == "save":
        doc = load_json_arg(args.doc)
        if not isinstance(doc, dict):
            raise RpcError(-32602, "trigger document must be a JSON object")
        doc = dict(doc)
        doc["name"] = args.name
        emit(client.call("trigger.save", doc), args.json)
        return


def cmd_obs(client, args):
    sub = args.obs_cmd
    if sub == "events":
        p = {"limit": args.limit}
        if args.type:
            p["type"] = args.type
        if args.guest:
            p["guest"] = args.guest
        if args.since:
            p["since"] = args.since
        emit(client.call("obs.events", p), args.json)
        return
    if sub == "metrics":
        emit(client.call("obs.metrics"), args.json)
        return
    if sub == "guest":
        p = {}
        if args.package:
            p["package"] = args.package
        emit(client.call("obs.guest", p), args.json)
        return
    if sub == "clear":
        emit(client.call("obs.events.clear"), args.json)
        return


def cmd_rpc(client, args):
    params = json.loads(args.params) if args.params else {}
    res = client.call(args.method, params, timeout=args.timeout)
    emit(res, args.json)


# ---------------------------------------------------------------------------------------------
# Argument parser
# ---------------------------------------------------------------------------------------------

def build_parser():
    p = argparse.ArgumentParser(prog="vrctl", description="VirtualRoot control API CLI")
    p.add_argument("--url", default=os.environ.get("VR_URL", DEFAULT_URL), help="API base URL (default %s)" % DEFAULT_URL)
    p.add_argument("--token", default=None, help="API token (or VR_TOKEN / ~/.vrctl-token)")
    p.add_argument("--json", action="store_true", help="print raw JSON")
    sub = p.add_subparsers(dest="cmd")

    sp = sub.add_parser("capabilities", help="show API version, features, layout and guests")
    sp.add_argument("--json", action="store_true")
    sp.set_defaults(func=cmd_capabilities)

    sp = sub.add_parser("guests", help="list or manage guests (launch/stop/clear-data/users/clone)")
    sp.add_argument("--user", type=int, default=None)
    gsub = sp.add_subparsers(dest="guests_cmd")

    def add_guest_user(x):
        x.add_argument("--user", type=int, default=argparse.SUPPRESS)

    x = gsub.add_parser("list", help="list installed guests (default)")
    add_guest_user(x)
    x.set_defaults(func=cmd_guests)
    x = gsub.add_parser("launch", help="launch a guest")
    x.add_argument("package"); add_guest_user(x); x.set_defaults(func=cmd_guests)
    x = gsub.add_parser("stop", help="stop all processes of a guest")
    x.add_argument("package"); x.add_argument("--process", default=None)
    add_guest_user(x); x.set_defaults(func=cmd_guests)
    x = gsub.add_parser("clear-data", help="clear guest data (scope: all, data, external, cache)")
    x.add_argument("package"); x.add_argument("--scope", default="all", choices=["all", "data", "external", "cache"])
    add_guest_user(x); x.set_defaults(func=cmd_guests)
    x = gsub.add_parser("users", help="list virtual users (instances)")
    x.set_defaults(func=cmd_guests)
    x = gsub.add_parser("create-user", help="create a virtual user (instance slot)")
    x.add_argument("user_id", type=int); x.set_defaults(func=cmd_guests)
    x = gsub.add_parser("delete-user", help="delete a virtual user and its apps/data")
    x.add_argument("user_id", type=int); x.set_defaults(func=cmd_guests)
    x = gsub.add_parser("clone", help="install an existing guest into another virtual user")
    x.add_argument("package"); x.add_argument("--to", type=int, required=True)
    x.add_argument("--from", dest="from_user", type=int, default=None)
    x.set_defaults(func=cmd_guests)
    sp.set_defaults(func=cmd_guests, guests_cmd=None)

    sp = sub.add_parser("guest", help="show one guest")
    sp.add_argument("package")
    sp.add_argument("--user", type=int, default=None)
    sp.set_defaults(func=cmd_guest)

    sp = sub.add_parser("processes", help="list running guest processes")
    sp.add_argument("--package")
    sp.add_argument("--user", type=int, default=None)
    sp.set_defaults(func=cmd_processes)

    sp = sub.add_parser("proc", help="host-side process inspection")
    psub = sp.add_subparsers(dest="proc_cmd", required=True)
    ip = psub.add_parser("info"); ip.add_argument("pid", type=int); ip.set_defaults(func=cmd_proc)
    cp = psub.add_parser("cmdline"); cp.add_argument("pid", type=int); cp.set_defaults(func=cmd_proc)
    mp = psub.add_parser("maps"); mp.add_argument("pid", type=int)
    mp.add_argument("--region"); mp.add_argument("--perms")
    mp.add_argument("--limit", type=int, default=0, help="0 = uncapped")
    mp.add_argument("--offset", type=int, default=0)
    mp.set_defaults(func=cmd_proc)

    # fs
    sp = sub.add_parser("fs", help="guest filesystem bridge")
    fsub = sp.add_subparsers(dest="fs_cmd", required=True)

    def add_target(x):
        x.add_argument("--package", "-p", default=None)
        x.add_argument("--scope", default=None, choices=["data", "external", "externalData", "app", "obb"])
        x.add_argument("--user", type=int, default=None)

    x = fsub.add_parser("resolve"); x.add_argument("path"); add_target(x); x.set_defaults(func=cmd_fs)
    x = fsub.add_parser("ls"); x.add_argument("path", nargs="?", default=""); add_target(x)
    x.add_argument("--recursive", "-R", action="store_true")
    x.add_argument("--max-depth", type=int, default=8)
    x.add_argument("--limit", type=int, default=1000)
    x.add_argument("--offset", type=int, default=0)
    x.set_defaults(func=cmd_fs)
    x = fsub.add_parser("stat"); x.add_argument("path"); add_target(x); x.add_argument("--hash", action="store_true"); x.set_defaults(func=cmd_fs)
    x = fsub.add_parser("cat"); x.add_argument("path"); add_target(x)
    x.add_argument("--offset", type=int, default=0)
    x.add_argument("--length", type=int, default=0, help="max bytes to read (0 = whole file)")
    x.add_argument("--out", "-o"); x.set_defaults(func=cmd_fs)
    x = fsub.add_parser("mkdir"); x.add_argument("path"); add_target(x); x.set_defaults(func=cmd_fs)
    x = fsub.add_parser("rm"); x.add_argument("path"); add_target(x); x.add_argument("--recursive", "-r", action="store_true"); x.set_defaults(func=cmd_fs)
    x = fsub.add_parser("mv"); x.add_argument("path"); x.add_argument("to"); add_target(x); x.add_argument("--to-scope", default=None); x.set_defaults(func=cmd_fs)
    x = fsub.add_parser("write"); x.add_argument("path"); add_target(x)
    x.add_argument("--text", default=None); x.add_argument("--append", action="store_true"); x.set_defaults(func=cmd_fs)
    x = fsub.add_parser("push"); x.add_argument("local"); x.add_argument("path"); add_target(x)
    x.add_argument("--chunk-size", type=int, default=DEFAULT_CHUNK); x.set_defaults(func=cmd_fs)
    x = fsub.add_parser("pull"); x.add_argument("path"); add_target(x)
    x.add_argument("--out", "-o", default=None); x.add_argument("--chunk-size", type=int, default=1024 * 1024); x.set_defaults(func=cmd_fs)
    x = fsub.add_parser("zip-import"); x.add_argument("local"); x.add_argument("path", nargs="?", default=""); add_target(x)
    x.add_argument("--strip-components", type=int, default=0); x.add_argument("--no-overwrite", action="store_true")
    x.add_argument("--keep-transfer", action="store_true"); x.add_argument("--chunk-size", type=int, default=DEFAULT_CHUNK); x.set_defaults(func=cmd_fs)
    x = fsub.add_parser("zip-export"); x.add_argument("path"); add_target(x)
    x.add_argument("--out", "-o", default=None); x.add_argument("--chunk-size", type=int, default=1024 * 1024); x.set_defaults(func=cmd_fs)
    x = fsub.add_parser("transfers"); x.set_defaults(func=cmd_fs)

    # mem
    sp = sub.add_parser("mem", help="in-process memory access")
    msub = sp.add_subparsers(dest="mem_cmd", required=True)

    def add_mem_target(x):
        x.add_argument("--pid", type=int, default=None)
        x.add_argument("--package", "-p", default=None)
        x.add_argument("--process", default=None, help="guest process suffix, e.g. ':BlockmanGo'")
        x.add_argument("--timeout", type=int, default=None, help="guest timeout in milliseconds")

    x = msub.add_parser("maps"); add_mem_target(x)
    x.add_argument("--region"); x.add_argument("--perms"); x.add_argument("--all", action="store_true")
    x.add_argument("--min-size"); x.add_argument("--offset", type=int, default=0); x.add_argument("--limit", type=int, default=200)
    x.set_defaults(func=cmd_mem)
    x = msub.add_parser("read"); x.add_argument("addr"); add_mem_target(x)
    x.add_argument("--length", type=int, default=256); x.add_argument("--hex", action="store_true"); x.add_argument("--out", "-o")
    x.add_argument("--live", action="store_true", help="ignore scan snapshots and read live memory")
    x.set_defaults(func=cmd_mem)
    x = msub.add_parser("scan"); add_mem_target(x)
    x.add_argument("--type", default="dword"); x.add_argument("--value", required=True); x.add_argument("--encoding")
    x.add_argument("--region"); x.add_argument("--writable-only", action="store_true"); x.add_argument("--include-special", action="store_true")
    x.add_argument("--start"); x.add_argument("--end"); x.add_argument("--max-matches", type=int, default=0)
    x.add_argument("--alignment", type=int, default=0); x.add_argument("--limit", type=int, default=100); x.add_argument("--offset", type=int, default=0)
    x.set_defaults(func=cmd_mem)
    x = msub.add_parser("refine"); x.add_argument("session"); add_mem_target(x)
    x.add_argument("--mode", required=True, help="eq|ne|increased|decreased|greater|less|changed|unchanged")
    x.add_argument("--value"); x.add_argument("--type"); x.add_argument("--limit", type=int, default=100); x.add_argument("--offset", type=int, default=0)
    x.set_defaults(func=cmd_mem)
    x = msub.add_parser("session"); x.add_argument("session"); add_mem_target(x)
    x.add_argument("--limit", type=int, default=100); x.add_argument("--offset", type=int, default=0); x.set_defaults(func=cmd_mem)
    x = msub.add_parser("close"); x.add_argument("session"); add_mem_target(x); x.set_defaults(func=cmd_mem)
    x = msub.add_parser("write"); x.add_argument("addr"); add_mem_target(x)
    x.add_argument("--guard", required=True, help="hex bytes currently at addr (from mem read)")
    x.add_argument("--hex", default=None); x.add_argument("--type", default="dword"); x.add_argument("--value", default=None)
    x.add_argument("--confirm", action="store_true"); x.set_defaults(func=cmd_mem)
    x = msub.add_parser("wait"); x.add_argument("addr"); add_mem_target(x)
    x.add_argument("--expect", required=True, help="expected hex bytes"); x.add_argument("--length", type=int, default=4)
    x.add_argument("--wait-timeout", type=int, default=10000); x.add_argument("--interval", type=int, default=100)
    x.set_defaults(func=cmd_mem)

    # hooks
    sp = sub.add_parser("hooks", help="native function entry hooks (Dobby, per guest process)")
    hsub = sp.add_subparsers(dest="hooks_cmd", required=True)

    def add_hook_target(x):
        x.add_argument("--pid", type=int, default=None)
        x.add_argument("--package", "-p", default=None)
        x.add_argument("--process", default=None)
        x.add_argument("--timeout", type=int, default=None, help="guest timeout in milliseconds")

    x = hsub.add_parser("list"); add_hook_target(x); x.set_defaults(func=cmd_hooks)
    x = hsub.add_parser("poll"); add_hook_target(x); x.add_argument("--handle", type=int, default=None); x.set_defaults(func=cmd_hooks)
    x = hsub.add_parser("install"); add_hook_target(x)
    x.add_argument("--symbol"); x.add_argument("--library", default=None, help="default libc.so")
    x.add_argument("--name", default=None); x.add_argument("--address", default=None)
    x.set_defaults(func=cmd_hooks)
    x = hsub.add_parser("uninstall"); add_hook_target(x); x.add_argument("--handle", type=int, required=True); x.set_defaults(func=cmd_hooks)
    x = hsub.add_parser("clear"); add_hook_target(x); x.set_defaults(func=cmd_hooks)

    # patch
    sp = sub.add_parser("patch", help="guarded patch plugins (memWrite, fsWrite, fsDelete)")
    psub = sp.add_subparsers(dest="patch_cmd", required=True)
    psub.add_parser("list").set_defaults(func=cmd_patch)
    x = psub.add_parser("status"); x.add_argument("--name", default=None); x.set_defaults(func=cmd_patch)
    x = psub.add_parser("get"); x.add_argument("name"); x.set_defaults(func=cmd_patch)
    x = psub.add_parser("delete"); x.add_argument("name"); x.set_defaults(func=cmd_patch)
    x = psub.add_parser("save"); x.add_argument("name"); x.add_argument("doc", help="JSON document or @file.json")
    x.add_argument("--description", default=None); x.add_argument("--guest", default=None); x.set_defaults(func=cmd_patch)
    x = psub.add_parser("apply"); x.add_argument("--name", default=None); x.add_argument("--ops", default=None, help="inline ops JSON or @file.json")
    x.add_argument("--guest", default=None); x.add_argument("--user", type=int, default=None)
    x.add_argument("--dry-run", action="store_true"); x.add_argument("--timeout", type=float, default=60.0); x.set_defaults(func=cmd_patch)
    x = psub.add_parser("revert"); x.add_argument("name"); x.add_argument("--timeout", type=float, default=60.0); x.set_defaults(func=cmd_patch)

    # script
    sp = sub.add_parser("script", help="host-side automation scripts")
    ssub = sp.add_subparsers(dest="script_cmd", required=True)
    ssub.add_parser("list").set_defaults(func=cmd_script)
    x = ssub.add_parser("get"); x.add_argument("name"); x.set_defaults(func=cmd_script)
    x = ssub.add_parser("delete"); x.add_argument("name"); x.set_defaults(func=cmd_script)
    x = ssub.add_parser("runs"); x.add_argument("--limit", type=int, default=20); x.set_defaults(func=cmd_script)
    x = ssub.add_parser("save"); x.add_argument("name"); x.add_argument("doc", help="JSON document or @file.json")
    x.add_argument("--description", default=None); x.set_defaults(func=cmd_script)
    x = ssub.add_parser("run"); x.add_argument("name", nargs="?", default=None)
    x.add_argument("--steps", default=None, help="inline steps JSON or @file.json")
    x.add_argument("--vars", default=None, help="JSON object with initial variables")
    x.add_argument("--dry-run", action="store_true"); x.add_argument("--full", action="store_true")
    x.add_argument("--timeout", type=int, default=None, help="timeout in milliseconds")
    x.add_argument("--max-steps", type=int, default=None); x.set_defaults(func=cmd_script)

    # trigger
    sp = sub.add_parser("trigger", help="automation triggers")
    tsub = sp.add_subparsers(dest="trigger_cmd", required=True)
    tsub.add_parser("list").set_defaults(func=cmd_trigger)
    x = tsub.add_parser("get"); x.add_argument("name"); x.set_defaults(func=cmd_trigger)
    x = tsub.add_parser("delete"); x.add_argument("name"); x.set_defaults(func=cmd_trigger)
    x = tsub.add_parser("reset"); x.add_argument("name"); x.set_defaults(func=cmd_trigger)
    x = tsub.add_parser("enable"); x.add_argument("name"); x.set_defaults(func=cmd_trigger)
    x = tsub.add_parser("disable"); x.add_argument("name"); x.set_defaults(func=cmd_trigger)
    x = tsub.add_parser("runs"); x.add_argument("name", nargs="?", default=None); x.add_argument("--limit", type=int, default=20); x.set_defaults(func=cmd_trigger)
    x = tsub.add_parser("save"); x.add_argument("name"); x.add_argument("doc", help="JSON document or @file.json"); x.set_defaults(func=cmd_trigger)

    # obs
    sp = sub.add_parser("obs", help="observability: events, metrics, guest snapshots")
    osub = sp.add_subparsers(dest="obs_cmd", required=True)
    x = osub.add_parser("events"); x.add_argument("--limit", type=int, default=50); x.add_argument("--type", default=None)
    x.add_argument("--guest", default=None); x.add_argument("--since", type=int, default=None); x.set_defaults(func=cmd_obs)
    osub.add_parser("metrics").set_defaults(func=cmd_obs)
    x = osub.add_parser("guest"); x.add_argument("--package", "-p", default=None); x.set_defaults(func=cmd_obs)
    osub.add_parser("clear").set_defaults(func=cmd_obs)

    # config
    sp = sub.add_parser("config", help="get or change control API configuration")
    csub = sp.add_subparsers(dest="config_cmd", required=True)
    csub.add_parser("get").set_defaults(func=cmd_config)
    x = csub.add_parser("set"); x.set_defaults(func=cmd_config)
    x.add_argument("--enable", action="store_true"); x.add_argument("--disable", action="store_true")
    x.add_argument("--readonly", action="store_true"); x.add_argument("--writable", action="store_true")
    x.add_argument("--allow-memory-write", action="store_true"); x.add_argument("--deny-memory-write", action="store_true")
    x.add_argument("--port", type=int); x.add_argument("--bind")
    x.add_argument("--rotate-token", action="store_true"); x.add_argument("--token", dest="new_token", default=None)
    x.add_argument("--socket-enabled", action="store_true"); x.add_argument("--socket-disabled", action="store_true")

    sp = sub.add_parser("log", help="show or clear the API audit log")
    sp.add_argument("--limit", type=int, default=100); sp.add_argument("--clear", action="store_true")
    sp.set_defaults(func=cmd_log)

    sp = sub.add_parser("rpc", help="raw JSON-RPC call")
    sp.add_argument("method"); sp.add_argument("params", nargs="?", default=None)
    sp.add_argument("--timeout", type=float, default=60.0)
    sp.set_defaults(func=cmd_rpc)
    return p


def resolve_token(args):
    if args.token:
        return args.token
    env = os.environ.get("VR_TOKEN")
    if env:
        return env.strip()
    path = os.environ.get("VR_TOKEN_FILE") or os.path.join(os.path.expanduser("~"), ".vrctl-token")
    try:
        with open(path, "r", encoding="utf-8") as f:
            return f.read().strip()
    except Exception:
        return ""


def main(argv=None):
    parser = build_parser()
    args = parser.parse_args(argv)
    if not getattr(args, "func", None):
        parser.print_help()
        return 2
    token = resolve_token(args)
    client = Client(args.url, token)
    try:
        args.func(client, args)
        return 0
    except RpcError as e:
        sys.stderr.write("error (%s): %s\n" % (e.code, e.message))
        return 1
    except BrokenPipeError:
        return 0
    except KeyboardInterrupt:
        return 130


if __name__ == "__main__":
    sys.exit(main())
