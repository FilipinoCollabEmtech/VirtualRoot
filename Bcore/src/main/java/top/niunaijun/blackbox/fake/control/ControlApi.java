package top.niunaijun.blackbox.fake.control;

import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.fake.debug.VirtualRootDebug;
import top.niunaijun.blackbox.fake.debug.VirtualRootDebugMailbox;

/**
 * JSON-RPC 2.0 dispatcher for the VirtualRoot control surface. Shared by the HTTP listener and
 * the abstract Unix socket listener in {@link ControlServer}.
 *
 * <p>Method names are namespaced: {@code guests.*}, {@code proc.*}, {@code fs.*}, {@code mem.*},
 * {@code config.*}, {@code log.*}, plus {@code ping} and {@code capabilities}.</p>
 *
 * <p>Read-only mode ({@link ControlConfig#readOnly}) rejects every method listed in
 * {@link #READ_ONLY_BLOCKED}. Memory writes additionally require
 * {@link ControlConfig#allowMemoryWrite}.</p>
 */
public final class ControlApi {
    public static final int API_VERSION = 1;
    public static final String API_NAME = "virtualroot-control";
    public static final String JSONRPC_VERSION = "2.0";

    private static final String[] METHODS = {
            "ping",
            "capabilities",
            "config.get",
            "config.set",
            "guests.list",
            "guests.get",
            "guests.processes",
            "guests.launch",
            "guests.stop",
            "guests.clearData",
            "guests.users",
            "guests.createUser",
            "guests.deleteUser",
            "guests.clone",
            "proc.info",
            "proc.cmdline",
            "proc.maps",
            "fs.resolve",
            "fs.list",
            "fs.stat",
            "fs.read",
            "fs.write",
            "fs.mkdir",
            "fs.rename",
            "fs.delete",
            "fs.push",
            "fs.pull",
            "fs.zipImport",
            "fs.zipExport",
            "fs.transferWrite",
            "fs.transferRead",
            "fs.transferList",
            "fs.transferDelete",
            "fs.watch",
            "mem.maps",
            "mem.read",
            "mem.scan",
            "mem.refine",
            "mem.session",
            "mem.close",
            "mem.write",
            "hooks.install",
            "hooks.uninstall",
            "hooks.list",
            "hooks.poll",
            "hooks.clear",
            "patch.list",
            "patch.get",
            "patch.save",
            "patch.delete",
            "patch.apply",
            "patch.revert",
            "patch.status",
            "script.list",
            "script.get",
            "script.save",
            "script.delete",
            "script.run",
            "script.runs",
            "trigger.list",
            "trigger.get",
            "trigger.save",
            "trigger.delete",
            "trigger.enable",
            "trigger.reset",
            "trigger.runs",
            "obs.events",
            "obs.metrics",
            "obs.guest",
            "obs.events.clear",
            "log.tail",
            "log.clear",
    };

    /** Methods rejected when {@link ControlConfig#readOnly} is true. */
    private static final Set<String> READ_ONLY_BLOCKED = new LinkedHashSet<String>(Arrays.asList(
            "fs.write", "fs.mkdir", "fs.rename", "fs.delete", "fs.push",
            "fs.zipImport", "fs.transferWrite", "fs.transferDelete",
            "mem.write",
            "guests.launch", "guests.stop", "guests.clearData",
            "guests.createUser", "guests.deleteUser", "guests.clone",
            "hooks.install", "hooks.uninstall", "hooks.clear",
            "patch.save", "patch.delete", "patch.apply", "patch.revert",
            "script.save", "script.delete",
            "trigger.save", "trigger.delete", "trigger.enable", "trigger.reset",
            "obs.events.clear"
    ));

    /** Methods that mutate memory; require {@link ControlConfig#allowMemoryWrite} even when not read-only. */
    private static final Set<String> MEMORY_WRITE = new LinkedHashSet<String>(Arrays.asList(
            "mem.write"
    ));

    private ControlApi() {
    }

    public static List<String> methods() {
        return new ArrayList<String>(Arrays.asList(METHODS));
    }

    /**
     * Executes one JSON-RPC request object and always returns a JSON-RPC response object.
     */
    public static JSONObject handleRpc(JSONObject request, String remote) {
        long started = System.currentTimeMillis();
        Object id = request == null ? null : request.opt("id");
        String method = request == null ? "" : request.optString("method", "");
        JSONObject params = request == null ? null : request.optJSONObject("params");
        if (params == null) {
            params = new JSONObject();
        }
        if (method == null || method.isEmpty()) {
            return errorResponse(id, ControlException.INVALID_REQUEST, "method is required");
        }
        VirtualRootEvents.inc("rpc.calls");
        try {
            JSONObject result = dispatch(method, params);
            long elapsed = System.currentTimeMillis() - started;
            ControlLog.record(method, summarize(method, params), true, null, remote, elapsed);
            recordRpcEvent(method, params, true, "", elapsed);
            return successResponse(id, result);
        } catch (ControlException e) {
            long elapsed = System.currentTimeMillis() - started;
            ControlLog.record(method, summarize(method, params), false,
                    e.code + " " + e.getMessage(), remote, elapsed);
            VirtualRootEvents.inc("rpc.errors");
            if (e.code == ControlException.READ_ONLY) {
                VirtualRootEvents.inc("rpc.readOnlyRejected");
            }
            recordRpcEvent(method, params, false, e.code + " " + e.getMessage(), elapsed);
            return errorResponse(id, e.code, e.getMessage());
        } catch (Throwable t) {
            long elapsed = System.currentTimeMillis() - started;
            ControlLog.record(method, summarize(method, params), false,
                    String.valueOf(t), remote, elapsed);
            VirtualRootEvents.inc("rpc.errors");
            recordRpcEvent(method, params, false, t.getClass().getSimpleName() + ": " + t.getMessage(), elapsed);
            return errorResponse(id, ControlException.INTERNAL_ERROR,
                    t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static void recordRpcEvent(String method, JSONObject params, boolean ok, String error, long elapsedMs) {
        try {
            if (method == null || method.isEmpty() || method.startsWith("obs.") || method.startsWith("log.")
                    || "ping".equals(method) || "capabilities".equals(method)) {
                return;
            }
            String guest = params == null ? "" : params.optString("package", params.optString("guest", ""));
            JSONObject extra = new JSONObject();
            put(extra, "method", method);
            put(extra, "ok", ok);
            put(extra, "elapsedMs", elapsedMs);
            if (!ok && error != null && !error.isEmpty()) {
                put(extra, "error", error.length() > 300 ? error.substring(0, 300) + "..." : error);
            }
            VirtualRootEvents.record("rpc", guest, method + (ok ? " ok " : " failed: " + error + " ") + elapsedMs + "ms", extra);
        } catch (Throwable ignored) {
        }
    }

    public static JSONObject dispatch(String method, JSONObject params) throws ControlException {
        ControlConfig config = ControlServer.getConfig();
        if (READ_ONLY_BLOCKED.contains(method) && config.readOnly) {
            throw ControlException.readOnly("server is in read-only mode (readOnly=true); "
                    + "set readOnly=false via config.set to allow " + method);
        }
        if (MEMORY_WRITE.contains(method) && !config.allowMemoryWrite) {
            throw new ControlException(ControlException.WRITE_NOT_ALLOWED,
                    "memory writes are disabled (set allowMemoryWrite=true and readOnly=false)");
        }
        if ("ping".equals(method)) {
            return ping();
        }
        if ("capabilities".equals(method)) {
            return capabilities(config);
        }
        if ("config.get".equals(method)) {
            return config.toJson(true);
        }
        if ("config.set".equals(method)) {
            return setConfig(params, config);
        }
        if ("guests.list".equals(method)) {
            int userId = params.optInt("userId", BlackBoxCore.getUserId());
            return VirtualRootGuests.list(userId);
        }
        if ("guests.get".equals(method)) {
            return VirtualRootGuests.get(params);
        }
        if ("guests.processes".equals(method) || "proc.list".equals(method)) {
            return VirtualRootGuests.processes(params);
        }
        if ("guests.launch".equals(method)) {
            return VirtualRootGuestManager.launch(params);
        }
        if ("guests.stop".equals(method)) {
            return VirtualRootGuestManager.stop(params);
        }
        if ("guests.clearData".equals(method)) {
            return VirtualRootGuestManager.clearData(params);
        }
        if ("guests.users".equals(method)) {
            return VirtualRootGuestManager.users(params);
        }
        if ("guests.createUser".equals(method)) {
            return VirtualRootGuestManager.createUser(params);
        }
        if ("guests.deleteUser".equals(method)) {
            return VirtualRootGuestManager.deleteUser(params);
        }
        if ("guests.clone".equals(method)) {
            return VirtualRootGuestManager.clone(params);
        }
        if ("proc.info".equals(method)) {
            return VirtualRootGuests.processInfo(params.optInt("pid", -1));
        }
        if ("proc.cmdline".equals(method)) {
            int pid = params.optInt("pid", -1);
            if (pid <= 0) {
                throw ControlException.invalid("pid is required");
            }
            JSONObject o = new JSONObject();
            put(o, "pid", pid);
            put(o, "cmdline", VirtualRootGuests.readCmdline(pid));
            return o;
        }
        if ("proc.maps".equals(method)) {
            return hostProcMaps(params);
        }
        if (method.startsWith("fs.")) {
            return fsDispatch(method, params, config);
        }
        if (method.startsWith("mem.")) {
            return memDispatch(method, params, config);
        }
        if (method.startsWith("hooks.")) {
            return hooksDispatch(method, params);
        }
        if (method.startsWith("patch.")) {
            return VirtualRootPatches.handle(method, params);
        }
        if (method.startsWith("script.")) {
            return VirtualRootScripts.handle(method, params);
        }
        if (method.startsWith("trigger.")) {
            return VirtualRootTriggers.handle(method, params);
        }
        if (method.startsWith("obs.")) {
            return VirtualRootEvents.handle(method, params);
        }
        if ("log.tail".equals(method)) {
            int limit = params.optInt("limit", 100);
            JSONObject o = new JSONObject();
            put(o, "file", ControlConfig.getLogFile() == null ? "" : ControlConfig.getLogFile().getAbsolutePath());
            put(o, "entries", ControlLog.tail(limit));
            return o;
        }
        if ("log.clear".equals(method)) {
            ControlLog.clear();
            JSONObject o = new JSONObject();
            put(o, "cleared", true);
            return o;
        }
        throw new ControlException(ControlException.METHOD_NOT_FOUND, "unknown method: " + method);
    }

    // ---------------------------------------------------------------------------------------
    // Capabilities / config
    // ---------------------------------------------------------------------------------------

    private static JSONObject ping() {
        JSONObject o = new JSONObject();
        put(o, "pong", true);
        put(o, "time", System.currentTimeMillis());
        put(o, "apiVersion", API_VERSION);
        put(o, "pid", android.os.Process.myPid());
        return o;
    }

    public static JSONObject capabilities(ControlConfig config) {
        JSONObject o = new JSONObject();
        put(o, "name", API_NAME);
        put(o, "apiVersion", API_VERSION);
        put(o, "minClientVersion", 1);
        put(o, "protocol", "json-rpc-2.0");
        put(o, "serverTime", System.currentTimeMillis());
        put(o, "device", deviceJson());
        put(o, "host", VirtualRootGuests.hostJson());

        boolean memWrite = !config.readOnly && config.allowMemoryWrite;
        JSONObject features = new JSONObject();
        put(features, "guests", true);
        put(features, "processes", true);
        put(features, "processMaps", true);
        put(features, "filesystem", true);
        put(features, "filesystemWrite", !config.readOnly);
        put(features, "filesystemWatch", true);
        put(features, "fileTransfers", true);
        put(features, "zipImportExport", true);
        put(features, "memoryMaps", true);
        put(features, "memoryRead", true);
        put(features, "memoryScan", true);
        put(features, "memoryRefine", true);
        put(features, "memoryWrite", memWrite);
        put(features, "memoryDump", false);
        put(features, "snapshotRestore", false);
        put(features, "plugins", true);
        put(features, "hooks", true);
        put(features, "nativeHooks", true);
        put(features, "patches", true);
        put(features, "scripting", true);
        put(features, "triggers", true);
        put(features, "observability", true);
        put(features, "eventStream", true);
        put(features, "metrics", true);
        put(features, "guestManagement", true);
        put(features, "guestLaunch", true);
        put(features, "guestStop", true);
        put(features, "guestClearData", true);
        put(features, "multiInstance", true);
        put(features, "hooksMutable", !config.readOnly);
        put(features, "patchesMutable", !config.readOnly);
        put(features, "triggerEngineRunning", VirtualRootTriggers.isEngineRunning());
        put(features, "auditLog", true);
        put(features, "socketTransport", config.socketEnabled);
        put(features, "httpTransport", config.enabled);
        put(o, "features", features);

        JSONObject c = config.toJson(false);
        put(c, "tokenConfigured", config.token != null && !config.token.isEmpty());
        put(o, "config", c);

        JSONObject auth = new JSONObject();
        put(auth, "required", true);
        put(auth, "httpHeaders", new JSONArray(Arrays.asList("Authorization: Bearer <token>", "X-VR-Token: <token>")));
        put(auth, "httpQuery", "token=<token>");
        put(auth, "socketField", "token");
        put(o, "auth", auth);

        JSONObject transports = new JSONObject();
        put(transports, "http", "http://" + config.bind + ":" + config.port);
        put(transports, "httpRpcPath", "/rpc");
        put(transports, "capabilitiesPath", "/capabilities");
        put(transports, "adbForwardHint", "adb forward tcp:" + config.port + " tcp:" + config.port);
        put(transports, "socketName", socketName());
        put(transports, "socketAddress", "abstract:" + socketName());
        put(o, "transports", transports);

        JSONObject layout = new JSONObject();
        File vroot = BEnvironment.getVirtualRoot();
        File ext = BEnvironment.getExternalVirtualRoot();
        put(layout, "virtualRoot", vroot == null ? "" : vroot.getAbsolutePath());
        put(layout, "externalVirtualRoot", ext == null ? "" : ext.getAbsolutePath());
        put(layout, "dataMapping", "/data/data/<pkg>/... -> <virtualRoot>/data/user/<userId>/<pkg>/...");
        put(layout, "externalMapping", "/sdcard/... -> <externalVirtualRoot>/storage/emulated/<userId>/...");
        put(layout, "externalDataMapping", "/sdcard/Android/data/<pkg>/... -> <externalVirtualRoot>/storage/emulated/<userId>/Android/data/<pkg>/...");
        put(layout, "apkMapping", "<virtualRoot>/data/app/<pkg>/base.apk");
        put(layout, "debugDir", VirtualRootDebugMailbox.getDebugDir() == null ? ""
                : VirtualRootDebugMailbox.getDebugDir().getAbsolutePath());
        put(layout, "controlConfig", ControlConfig.getConfigFile() == null ? ""
                : ControlConfig.getConfigFile().getAbsolutePath());
        put(layout, "transfersDir", ControlConfig.getTransfersDir() == null ? ""
                : ControlConfig.getTransfersDir().getAbsolutePath());
        File debugDir = VirtualRootDebugMailbox.getDebugDir();
        put(layout, "patchesDir", debugDir == null ? "" : new File(debugDir, "patches").getAbsolutePath());
        put(layout, "scriptsDir", debugDir == null ? "" : new File(debugDir, "scripts").getAbsolutePath());
        put(layout, "triggersDir", debugDir == null ? "" : new File(debugDir, "triggers").getAbsolutePath());
        put(layout, "eventsLog", debugDir == null ? "" : new File(debugDir, "vr-events.log").getAbsolutePath());
        put(o, "layout", layout);

        JSONArray methods = new JSONArray();
        for (String m : METHODS) {
            methods.put(m);
        }
        put(o, "methods", methods);

        // Compact guest list (full details via guests.list / guests.get).
        JSONObject guestList = VirtualRootGuests.list(BlackBoxCore.getUserId());
        JSONArray full = guestList.optJSONArray("guests");
        JSONArray compact = new JSONArray();
        if (full != null) {
            for (int i = 0; i < full.length(); i++) {
                JSONObject g = full.optJSONObject(i);
                if (g == null) {
                    continue;
                }
                JSONObject s = new JSONObject();
                put(s, "package", g.optString("package", ""));
                put(s, "label", g.optString("label", ""));
                put(s, "state", g.optString("state", "stopped"));
                put(s, "pids", g.optJSONArray("pids"));
                put(s, "dataRoot", g.optString("dataRoot", ""));
                put(s, "externalDataRoot", g.optString("externalDataRoot", ""));
                compact.put(s);
            }
        }
        put(o, "guests", compact);
        return o;
    }

    private static JSONObject deviceJson() {
        JSONObject d = new JSONObject();
        put(d, "manufacturer", Build.MANUFACTURER);
        put(d, "model", Build.MODEL);
        put(d, "device", Build.DEVICE);
        put(d, "sdkInt", Build.VERSION.SDK_INT);
        put(d, "release", Build.VERSION.RELEASE);
        put(d, "abis", new JSONArray(Arrays.asList(Build.SUPPORTED_ABIS)));
        return d;
    }

    private static JSONObject setConfig(JSONObject params, ControlConfig current) throws ControlException {
        ControlConfig next = current.copy();
        if (params.has("enabled")) {
            next.enabled = params.optBoolean("enabled");
        }
        if (params.has("readOnly")) {
            next.readOnly = params.optBoolean("readOnly");
        }
        if (params.has("allowMemoryWrite")) {
            next.allowMemoryWrite = params.optBoolean("allowMemoryWrite");
        }
        if (params.has("socketEnabled")) {
            next.socketEnabled = params.optBoolean("socketEnabled");
        }
        if (params.has("bind")) {
            String bind = params.optString("bind", "").trim();
            if (bind.isEmpty()) {
                throw ControlException.invalid("bind must not be empty");
            }
            next.bind = bind;
        }
        if (params.has("port")) {
            int port = params.optInt("port", -1);
            if (port < 1024 || port > 65535) {
                throw ControlException.invalid("port must be between 1024 and 65535");
            }
            next.port = port;
        }
        if (params.has("token")) {
            String token = params.optString("token", "").trim();
            if (token.length() < 8) {
                throw ControlException.invalid("token must be at least 8 characters");
            }
            next.token = token;
        }
        if (params.optBoolean("rotateToken", false)) {
            next.token = ControlConfig.randomToken();
        }
        ControlConfig.save(next);
        ControlServer.applyConfig(next);
        ControlLog.record("config.set", next.toJson(false).toString(), true, null, "local", 0);
        return next.toJson(true);
    }

    // ---------------------------------------------------------------------------------------
    // Filesystem
    // ---------------------------------------------------------------------------------------

    private static JSONObject fsDispatch(String method, JSONObject params, ControlConfig config)
            throws ControlException {
        if ("fs.resolve".equals(method)) {
            return VirtualRootFs.resolveInfo(params);
        }
        if ("fs.list".equals(method)) {
            return VirtualRootFs.list(params);
        }
        if ("fs.stat".equals(method)) {
            return VirtualRootFs.stat(params);
        }
        if ("fs.read".equals(method)) {
            return VirtualRootFs.read(params);
        }
        if ("fs.write".equals(method)) {
            return VirtualRootFs.write(params);
        }
        if ("fs.mkdir".equals(method)) {
            return VirtualRootFs.mkdir(params);
        }
        if ("fs.rename".equals(method)) {
            return VirtualRootFs.rename(params);
        }
        if ("fs.delete".equals(method)) {
            return VirtualRootFs.delete(params);
        }
        if ("fs.push".equals(method)) {
            return VirtualRootFs.push(params);
        }
        if ("fs.pull".equals(method)) {
            return VirtualRootFs.pull(params);
        }
        if ("fs.zipImport".equals(method)) {
            return VirtualRootFs.zipImport(params);
        }
        if ("fs.zipExport".equals(method)) {
            return VirtualRootFs.zipExport(params);
        }
        if ("fs.transferWrite".equals(method)) {
            return VirtualRootFs.transferWrite(params);
        }
        if ("fs.transferRead".equals(method)) {
            return VirtualRootFs.transferRead(params);
        }
        if ("fs.transferList".equals(method)) {
            return VirtualRootFs.transferList(params);
        }
        if ("fs.transferDelete".equals(method)) {
            return VirtualRootFs.transferDelete(params);
        }
        if ("fs.watch".equals(method)) {
            return VirtualRootFs.watch(params);
        }
        throw new ControlException(ControlException.METHOD_NOT_FOUND, "unknown method: " + method);
    }

    // ---------------------------------------------------------------------------------------
    // Memory (forwarded to the in-process guest agent)
    // ---------------------------------------------------------------------------------------

    private static JSONObject memDispatch(String method, JSONObject params, ControlConfig config)
            throws ControlException {
        String action;
        long defaultTimeout;
        if ("mem.maps".equals(method)) {
            action = "mem_maps";
            defaultTimeout = 10000L;
        } else if ("mem.read".equals(method)) {
            action = "mem_read";
            defaultTimeout = 10000L;
        } else if ("mem.scan".equals(method)) {
            action = "mem_scan";
            defaultTimeout = 120000L;
        } else if ("mem.refine".equals(method)) {
            action = "mem_refine";
            defaultTimeout = 60000L;
        } else if ("mem.session".equals(method)) {
            action = "mem_session";
            defaultTimeout = 10000L;
        } else if ("mem.close".equals(method)) {
            action = "mem_close";
            defaultTimeout = 10000L;
        } else if ("mem.write".equals(method)) {
            action = "mem_write";
            defaultTimeout = 15000L;
        } else {
            throw new ControlException(ControlException.METHOD_NOT_FOUND, "unknown method: " + method);
        }
        int pid = targetPid(params);
        JSONObject guestParams = new JSONObject();
        try {
            guestParams.put("action", action);
            java.util.Iterator<String> keys = params.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if ("timeoutMs".equals(key)) {
                    continue;
                }
                guestParams.put(key, params.opt(key));
            }
            if ("mem_write".equals(action)) {
                guestParams.put("allowWrite", true);
            }
        } catch (Throwable ignored) {
        }
        long timeout = params.optLong("timeoutMs", defaultTimeout);
        timeout = Math.max(500L, Math.min(timeout, 300000L));
        JSONObject response = VirtualRootDebugMailbox.call(pid, action, guestParams, timeout);
        if (response == null) {
            throw new ControlException(ControlException.GUEST_UNAVAILABLE,
                    "no response from guest process " + pid + " (is it running? does it have the debug agent?)");
        }
        String error = response.optString("error", "");
        if (error != null && !error.isEmpty()) {
            throw new ControlException(ControlException.GUEST_ERROR, error);
        }
        JSONObject out = new JSONObject();
        try {
            java.util.Iterator<String> keys = response.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if ("nonce".equals(key) || "kind".equals(key) || "protocol".equals(key)) {
                    continue;
                }
                out.put(key, response.opt(key));
            }
        } catch (Throwable ignored) {
        }
        put(out, "method", method);
        return out;
    }

    // ---------------------------------------------------------------------------------------
    // Hooks (forwarded to the in-process guest agent, Dobby instrumentation)
    // ---------------------------------------------------------------------------------------

    private static JSONObject hooksDispatch(String method, JSONObject params) throws ControlException {
        String action;
        if ("hooks.install".equals(method)) {
            action = "hook_install";
        } else if ("hooks.uninstall".equals(method)) {
            action = "hook_uninstall";
        } else if ("hooks.list".equals(method)) {
            action = "hook_list";
        } else if ("hooks.poll".equals(method)) {
            action = "hook_poll";
        } else if ("hooks.clear".equals(method)) {
            action = "hook_clear";
        } else {
            throw new ControlException(ControlException.METHOD_NOT_FOUND, "unknown method: " + method);
        }
        int pid = targetPid(params);
        JSONObject guestParams = new JSONObject();
        try {
            guestParams.put("action", action);
            java.util.Iterator<String> keys = params.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if ("timeoutMs".equals(key)) {
                    continue;
                }
                guestParams.put(key, params.opt(key));
            }
        } catch (Throwable ignored) {
        }
        long timeout = params.optLong("timeoutMs", 10000L);
        timeout = Math.max(500L, Math.min(timeout, 60000L));
        JSONObject response = VirtualRootDebugMailbox.call(pid, action, guestParams, timeout);
        if (response == null) {
            throw new ControlException(ControlException.GUEST_UNAVAILABLE,
                    "no response from guest process " + pid + " (is it running? does it have the debug agent?)");
        }
        String error = response.optString("error", "");
        if (error != null && !error.isEmpty()) {
            throw new ControlException(ControlException.GUEST_ERROR, error);
        }
        JSONObject out = new JSONObject();
        try {
            java.util.Iterator<String> keys = response.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if ("nonce".equals(key) || "kind".equals(key) || "protocol".equals(key)) {
                    continue;
                }
                out.put(key, response.opt(key));
            }
        } catch (Throwable ignored) {
        }
        put(out, "method", method);
        String guest = guestOf(params);
        if ("hooks.install".equals(method)) {
            VirtualRootEvents.inc("hooks.installed");
            VirtualRootEvents.record("hook.install", guest, "installed hook " + out.optString("name", "")
                    + " (" + out.optString("symbol", "") + " in " + out.optString("library", "") + ") pid "
                    + out.optInt("pid", pid) + " handle " + out.optInt("handle", -1));
        } else if ("hooks.uninstall".equals(method)) {
            VirtualRootEvents.inc("hooks.uninstalled");
            VirtualRootEvents.record("hook.uninstall", guest, "uninstalled hook " + out.optString("name", "")
                    + " pid " + out.optInt("pid", pid) + " handle " + out.optInt("handle", -1));
        } else if ("hooks.clear".equals(method)) {
            VirtualRootEvents.record("hook.clear", guest, "cleared " + out.optInt("cleared", 0)
                    + " hooks pid " + out.optInt("pid", pid));
        }
        return out;
    }

    private static String guestOf(JSONObject params) {
        if (params == null) {
            return "";
        }
        return params.optString("package", params.optString("guest", ""));
    }

    public static int targetPid(JSONObject params) throws ControlException {
        int pid = params.optInt("pid", -1);
        if (pid > 0) {
            return pid;
        }
        String pkg = params.optString("package", "").trim();
        String proc = params.optString("process", "").trim();
        int userId = params.has("userId") ? params.optInt("userId", -1) : -1;
        if (pkg.isEmpty()) {
            throw ControlException.invalid("pid (or package) is required");
        }
        JSONObject best = null;
        for (JSONObject p : VirtualRootGuests.runningProcesses()) {
            if (!pkg.equals(p.optString("guestPackage", ""))) {
                continue;
            }
            if (userId >= 0 && p.optInt("userId", -1) != userId) {
                continue;
            }
            String gp = p.optString("guestProcess", "");
            if (!proc.isEmpty() && !gp.equals(proc) && !gp.endsWith(":" + proc)) {
                continue;
            }
            if (best == null || gp.equals(pkg)) {
                best = p;
            }
        }
        if (best == null) {
            throw new ControlException(ControlException.GUEST_UNAVAILABLE,
                    "no running process for " + pkg + (proc.isEmpty() ? "" : ":" + proc));
        }
        return best.optInt("pid", -1);
    }

    // ---------------------------------------------------------------------------------------
    // Host-side /proc reader (same-UID guest processes are readable by the host)
    // ---------------------------------------------------------------------------------------

    private static JSONObject hostProcMaps(JSONObject params) throws ControlException {
        int pid = params.optInt("pid", -1);
        if (pid <= 0) {
            throw ControlException.invalid("pid is required");
        }
        File file = new File("/proc/" + pid + "/maps");
        if (!file.isFile()) {
            throw ControlException.notFound("no such process: " + pid);
        }
        String region = params.optString("region", params.optString("filter", ""));
        String perms = params.optString("perms", "");
        int limit = params.optInt("limit", 0); // 0 = uncapped
        int offset = Math.max(0, params.optInt("offset", 0));
        JSONArray arr = new JSONArray();
        int total = 0;
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(new FileReader(file));
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                String[] parts = trimmed.split("\\s+", 6);
                if (parts.length < 5) {
                    continue;
                }
                String p = parts[1];
                if (region != null && !region.isEmpty() && !trimmed.contains(region)) {
                    continue;
                }
                if (perms != null && !perms.isEmpty()) {
                    boolean ok = true;
                    for (int i = 0; i < perms.length(); i++) {
                        char c = perms.charAt(i);
                        if (c != '-' && c != ' ' && p.indexOf(c) < 0) {
                            ok = false;
                            break;
                        }
                    }
                    if (!ok) {
                        continue;
                    }
                }
                total++;
                if (total <= offset) {
                    continue;
                }
                if (limit > 0 && arr.length() >= limit) {
                    continue;
                }
                int dash = parts[0].indexOf('-');
                JSONObject e = new JSONObject();
                try {
                    long start = Long.parseLong(parts[0].substring(0, dash), 16);
                    long end = Long.parseLong(parts[0].substring(dash + 1), 16);
                    put(e, "start", start);
                    put(e, "end", end);
                    put(e, "startHex", "0x" + Long.toHexString(start));
                    put(e, "endHex", "0x" + Long.toHexString(end));
                    put(e, "size", end - start);
                } catch (Throwable ignored) {
                }
                put(e, "perms", p);
                put(e, "offset", parts[2]);
                put(e, "dev", parts[3]);
                put(e, "inode", parts[4]);
                put(e, "path", parts.length > 5 ? parts[5].trim() : "");
                arr.put(e);
            }
        } catch (Throwable t) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "cannot read maps: " + t.getMessage());
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (Throwable ignored) {
                }
            }
        }
        JSONObject out = new JSONObject();
        put(out, "pid", pid);
        put(out, "total", total);
        put(out, "returned", arr.length());
        put(out, "maps", arr);
        return out;
    }

    // ---------------------------------------------------------------------------------------
    // Public helpers for the HTTP / socket listeners
    // ---------------------------------------------------------------------------------------

    public static String socketName() {
        String host;
        try {
            host = BlackBoxCore.getHostPkg();
        } catch (Throwable t) {
            host = "host";
        }
        return ControlConfig.SOCKET_NAME + "-" + host;
    }

    public static JSONObject successResponse(Object id, JSONObject result) {
        JSONObject o = new JSONObject();
        try {
            o.put("jsonrpc", JSONRPC_VERSION);
            o.put("id", id == null ? JSONObject.NULL : id);
            o.put("result", result == null ? new JSONObject() : result);
        } catch (Throwable ignored) {
        }
        return o;
    }

    public static JSONObject errorResponse(Object id, int code, String message) {
        JSONObject o = new JSONObject();
        try {
            o.put("jsonrpc", JSONRPC_VERSION);
            o.put("id", id == null ? JSONObject.NULL : id);
            JSONObject err = new JSONObject();
            err.put("code", code);
            err.put("message", message == null ? "" : message);
            o.put("error", err);
        } catch (Throwable ignored) {
        }
        return o;
    }

    /** True when {@code candidate} equals the configured token (constant-time comparison). */
    public static boolean checkToken(String candidate, ControlConfig config) {
        if (candidate == null || config == null || config.token == null || config.token.isEmpty()) {
            return false;
        }
        String a = candidate.trim();
        String b = config.token;
        if (a.length() != b.length()) {
            return false;
        }
        int diff = 0;
        for (int i = 0; i < a.length(); i++) {
            diff |= a.charAt(i) ^ b.charAt(i);
        }
        return diff == 0;
    }

    private static String summarize(String method, JSONObject params) {
        if (params == null || params.length() == 0) {
            return "";
        }
        JSONObject copy = new JSONObject();
        try {
            java.util.Iterator<String> keys = params.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                Object value = params.opt(key);
                if ("data".equals(key) && value instanceof String) {
                    copy.put(key, "<base64 " + ((String) value).length() + " chars>");
                } else if ("token".equals(key)) {
                    copy.put(key, "<redacted>");
                } else if (value instanceof String && ((String) value).length() > 200) {
                    copy.put(key, ((String) value).substring(0, 200) + "...");
                } else {
                    copy.put(key, value);
                }
            }
        } catch (Throwable ignored) {
        }
        return copy.toString();
    }

    private static void put(JSONObject o, String key, Object value) {
        try {
            o.put(key, value);
        } catch (Throwable ignored) {
        }
    }

    static String describeMethods() {
        StringBuilder sb = new StringBuilder();
        for (String m : METHODS) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(m);
        }
        return String.format(Locale.US, "%s", sb);
    }
}
