package top.niunaijun.blackbox.fake.control;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;

import top.niunaijun.blackbox.fake.debug.VirtualRootDebugMailbox;

/**
 * Pluggable patch definitions ({@code patch.*}) applied through the same guarded gates as
 * direct filesystem/memory calls.
 *
 * <p>A patch is a named list of operations persisted in
 * {@code <files>/vr-debug/patches/<name>.json}:</p>
 * <ul>
 *   <li>{@code memWrite} - guarded, verified memory write ({@code address}, hex {@code value}
 *       or {@code data}, required hex {@code guard}; target via {@code pid} or
 *       {@code package}/{@code process} or the patch's default {@code guest}).</li>
 *   <li>{@code fsWrite} - write {@code text} (UTF-8) or base64 {@code data} to a guest file
 *       ({@code target} or {@code package}/{@code scope}/{@code path}).</li>
 *   <li>{@code fsDelete} - delete a guest file/directory ({@code recursive?}).</li>
 * </ul>
 *
 * <p>Applied operations are recorded in {@code <name>.state.json} with the original bytes so
 * {@code patch.revert} can restore them (memory originals while the process is alive, files
 * from the stored backup).</p>
 */
public final class VirtualRootPatches {
    private static final int MAX_BACKUP_BYTES = 2 * 1024 * 1024;
    private static final int MAX_PATCH_BYTES = 512 * 1024;

    private VirtualRootPatches() {
    }

    // ---------------------------------------------------------------------------------------
    // Storage
    // ---------------------------------------------------------------------------------------

    private static File getPatchesDir() {
        File dir = VirtualRootDebugMailbox.getDebugDir();
        if (dir == null) {
            return null;
        }
        return new File(dir, "patches");
    }

    private static File patchFile(String name) throws ControlException {
        File dir = VirtualRootScripts.ensureDir(getPatchesDir());
        return new File(dir, VirtualRootScripts.validateName(name) + ".json");
    }

    private static File stateFile(String name) throws ControlException {
        File dir = VirtualRootScripts.ensureDir(getPatchesDir());
        return new File(dir, VirtualRootScripts.validateName(name) + ".state.json");
    }

    private static JSONObject readJson(File file, String kind) throws ControlException {
        if (file == null || !file.isFile()) {
            throw ControlException.notFound(kind + " not found: " + (file == null ? "" : file.getName()));
        }
        if (file.length() > MAX_PATCH_BYTES) {
            throw ControlException.invalid(kind + " file too large: " + file.length());
        }
        String text = VirtualRootDebugMailbox.readText(file);
        if (text == null || text.trim().isEmpty()) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "empty " + kind + " file: " + file.getName());
        }
        try {
            return new JSONObject(text);
        } catch (Throwable t) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "invalid " + kind + " JSON: " + t.getMessage());
        }
    }

    // ---------------------------------------------------------------------------------------
    // API
    // ---------------------------------------------------------------------------------------

    public static JSONObject handle(String method, JSONObject params) throws ControlException {
        if ("patch.list".equals(method)) {
            return list();
        }
        if ("patch.get".equals(method)) {
            return get(params);
        }
        if ("patch.save".equals(method)) {
            return save(params);
        }
        if ("patch.delete".equals(method)) {
            return delete(params);
        }
        if ("patch.apply".equals(method)) {
            return apply(params);
        }
        if ("patch.revert".equals(method)) {
            return revert(params);
        }
        if ("patch.status".equals(method)) {
            return status(params);
        }
        throw new ControlException(ControlException.METHOD_NOT_FOUND, "unknown method: " + method);
    }

    private static JSONObject list() throws ControlException {
        JSONArray arr = new JSONArray();
        File dir = getPatchesDir();
        if (dir != null && dir.isDirectory()) {
            File[] files = dir.listFiles();
            List<File> sorted = new ArrayList<>();
            if (files != null) {
                for (File f : files) {
                    if (f != null && f.isFile() && f.getName().endsWith(".json")
                            && !f.getName().endsWith(".state.json")) {
                        sorted.add(f);
                    }
                }
            }
            Collections.sort(sorted, new Comparator<File>() {
                @Override
                public int compare(File a, File b) {
                    return a.getName().compareToIgnoreCase(b.getName());
                }
            });
            for (File f : sorted) {
                JSONObject item = new JSONObject();
                try {
                    JSONObject doc = readJson(f, "patch");
                    String name = doc.optString("name", f.getName().substring(0, f.getName().length() - 5));
                    put(item, "name", name);
                    put(item, "description", doc.optString("description", ""));
                    put(item, "guest", doc.optString("guest", ""));
                    JSONArray ops = doc.optJSONArray("ops");
                    put(item, "opCount", ops == null ? 0 : ops.length());
                    put(item, "updatedAt", doc.optLong("updatedAt", 0L));
                    put(item, "mtime", f.lastModified());
                    File sf = new File(f.getParentFile(), name + ".state.json");
                    put(item, "applied", sf.isFile());
                } catch (Throwable t) {
                    put(item, "name", f.getName().substring(0, f.getName().length() - 5));
                    put(item, "error", String.valueOf(t.getMessage()));
                }
                arr.put(item);
            }
        }
        JSONObject o = new JSONObject();
        put(o, "patches", arr);
        put(o, "count", arr.length());
        return o;
    }

    private static JSONObject get(JSONObject params) throws ControlException {
        String name = VirtualRootScripts.validateName(params == null ? "" : params.optString("name", ""));
        JSONObject doc = readJson(patchFile(name), "patch");
        JSONObject o = new JSONObject();
        put(o, "name", name);
        put(o, "patch", doc);
        File sf = stateFile(name);
        if (sf.isFile()) {
            try {
                put(o, "state", readJson(sf, "state"));
            } catch (Throwable ignored) {
            }
        }
        return o;
    }

    private static JSONObject save(JSONObject params) throws ControlException {
        if (params == null) {
            throw ControlException.invalid("params required");
        }
        String name = VirtualRootScripts.validateName(params.optString("name", ""));
        JSONArray ops = params.optJSONArray("ops");
        if (ops == null || ops.length() == 0) {
            throw ControlException.invalid("ops array is required and must not be empty");
        }
        if (ops.length() > 64) {
            throw ControlException.invalid("too many ops (max 64)");
        }
        validateOps(ops);
        File file = patchFile(name);
        if (file.exists() && !params.optBoolean("overwrite", true)) {
            throw ControlException.invalid("patch already exists: " + name + " (pass overwrite=true)");
        }
        JSONObject doc = new JSONObject();
        long now = System.currentTimeMillis();
        put(doc, "name", name);
        put(doc, "description", params.optString("description", ""));
        put(doc, "guest", params.optString("guest", params.optString("package", "")));
        put(doc, "userId", params.optInt("userId", 0));
        put(doc, "ops", ops);
        put(doc, "updatedAt", now);
        if (!VirtualRootDebugMailbox.writeAtomic(file, doc.toString().getBytes(StandardCharsets.UTF_8))) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "failed to write patch: " + name);
        }
        File sf = stateFile(name);
        if (sf.exists()) {
            //noinspection ResultOfMethodCallIgnored
            sf.delete();
        }
        VirtualRootEvents.record("patch.save", doc.optString("guest", ""), "saved patch " + name + " (" + ops.length() + " ops)");
        return doc;
    }

    private static void validateOps(JSONArray ops) throws ControlException {
        for (int i = 0; i < ops.length(); i++) {
            JSONObject op = ops.optJSONObject(i);
            if (op == null) {
                throw ControlException.invalid("op " + i + " must be an object");
            }
            String type = op.optString("type", "");
            if ("memWrite".equals(type)) {
                String addr = op.optString("address", op.optString("addr", "")).trim();
                if (addr.isEmpty() || parseLong(addr, -1L) < 0L) {
                    throw ControlException.invalid("op " + i + ": memWrite requires a valid address");
                }
                String dataHex = hexData(op);
                String guard = normalizeHex(op.optString("guard", ""));
                if (dataHex.isEmpty() || guard.isEmpty()) {
                    throw ControlException.invalid("op " + i + ": memWrite requires hex value/data and guard");
                }
                if ((dataHex.length() & 1) != 0 || (guard.length() & 1) != 0) {
                    throw ControlException.invalid("op " + i + ": memWrite hex strings must have an even length");
                }
                if (dataHex.length() != guard.length()) {
                    throw ControlException.invalid("op " + i + ": memWrite guard length must equal value length");
                }
            } else if ("fsWrite".equals(type)) {
                if (op.optJSONObject("target") == null && op.optString("path", "").trim().isEmpty()) {
                    throw ControlException.invalid("op " + i + ": fsWrite requires target or path");
                }
                if (!op.has("text") && !op.has("data")) {
                    throw ControlException.invalid("op " + i + ": fsWrite requires text or data");
                }
            } else if ("fsDelete".equals(type)) {
                if (op.optJSONObject("target") == null && op.optString("path", "").trim().isEmpty()) {
                    throw ControlException.invalid("op " + i + ": fsDelete requires target or path");
                }
            } else {
                throw ControlException.invalid("op " + i + ": unsupported type '" + type + "' (use memWrite, fsWrite or fsDelete)");
            }
        }
    }

    private static JSONObject delete(JSONObject params) throws ControlException {
        String name = VirtualRootScripts.validateName(params == null ? "" : params.optString("name", ""));
        File file = patchFile(name);
        File sf = stateFile(name);
        boolean existed = file.exists() || sf.exists();
        if (file.exists() && !file.delete()) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "failed to delete patch: " + name);
        }
        if (sf.exists()) {
            //noinspection ResultOfMethodCallIgnored
            sf.delete();
        }
        if (!existed) {
            throw ControlException.notFound("patch not found: " + name);
        }
        JSONObject o = new JSONObject();
        put(o, "name", name);
        put(o, "deleted", true);
        VirtualRootEvents.record("patch.delete", "", "deleted patch " + name);
        return o;
    }

    private static JSONObject status(JSONObject params) throws ControlException {
        String name = params == null ? "" : params.optString("name", "").trim();
        if (!name.isEmpty()) {
            name = VirtualRootScripts.validateName(name);
            File sf = stateFile(name);
            JSONObject o = new JSONObject();
            put(o, "name", name);
            put(o, "applied", sf.isFile());
            if (sf.isFile()) {
                put(o, "state", readJson(sf, "state"));
            }
            return o;
        }
        JSONArray arr = new JSONArray();
        File dir = getPatchesDir();
        if (dir != null && dir.isDirectory()) {
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f == null || !f.isFile() || !f.getName().endsWith(".state.json")) {
                        continue;
                    }
                    JSONObject item = new JSONObject();
                    String n = f.getName().substring(0, f.getName().length() - ".state.json".length());
                    put(item, "name", n);
                    put(item, "applied", true);
                    try {
                        JSONObject st = readJson(f, "state");
                        JSONArray ops = st.optJSONArray("ops");
                        put(item, "opCount", ops == null ? 0 : ops.length());
                        put(item, "updatedAt", st.optLong("updatedAt", 0L));
                    } catch (Throwable ignored) {
                    }
                    arr.put(item);
                }
            }
        }
        JSONObject o = new JSONObject();
        put(o, "applied", arr);
        put(o, "count", arr.length());
        return o;
    }

    // ---------------------------------------------------------------------------------------
    // Apply
    // ---------------------------------------------------------------------------------------

    private static JSONObject apply(JSONObject params) throws ControlException {
        if (params == null) {
            params = new JSONObject();
        }
        String name;
        JSONArray ops;
        String defaultGuest;
        int defaultUserId;
        boolean dryRun = params.optBoolean("dryRun", false);
        if (params.has("name") && !params.isNull("name") && !params.optString("name", "").trim().isEmpty()) {
            name = VirtualRootScripts.validateName(params.optString("name", ""));
            JSONObject doc = readJson(patchFile(name), "patch");
            ops = doc.optJSONArray("ops");
            defaultGuest = params.has("guest") ? params.optString("guest", "") : doc.optString("guest", "");
            defaultUserId = params.has("userId") ? params.optInt("userId", 0) : doc.optInt("userId", 0);
        } else {
            ops = params.optJSONArray("ops");
            if (ops == null || ops.length() == 0) {
                throw ControlException.invalid("name or ops is required");
            }
            validateOps(ops);
            name = VirtualRootScripts.validateName(params.optString("patchName",
                    "adhoc-" + Long.toString(System.currentTimeMillis(), 36)));
            defaultGuest = params.optString("guest", params.optString("package", ""));
            defaultUserId = params.optInt("userId", 0);
        }
        if (ops == null || ops.length() == 0) {
            throw ControlException.invalid("patch has no ops: " + name);
        }
        JSONArray appliedOps = new JSONArray();
        JSONArray opLog = new JSONArray();
        long started = System.currentTimeMillis();
        for (int i = 0; i < ops.length(); i++) {
            JSONObject op = ops.optJSONObject(i);
            if (op == null) {
                throw ControlException.invalid("op " + i + " must be an object");
            }
            String type = op.optString("type", "");
            try {
                JSONObject result = applyOne(op, type, defaultGuest, defaultUserId, dryRun);
                JSONObject entry = new JSONObject();
                put(entry, "index", i);
                put(entry, "type", type);
                put(entry, "ok", true);
                put(entry, "result", result);
                opLog.put(entry);
                if (!dryRun && result.optJSONObject("_state") != null) {
                    appliedOps.put(result.optJSONObject("_state"));
                    result.remove("_state");
                }
            } catch (ControlException e) {
                if (!dryRun && appliedOps.length() > 0) {
                    appendState(name, appliedOps, System.currentTimeMillis());
                }
                VirtualRootEvents.record("patch.error", defaultGuest, "patch " + name + " op " + i
                        + " (" + type + ") failed: " + e.getMessage());
                throw new ControlException(e.code, "op " + i + " (" + type + "): " + e.getMessage());
            } catch (Throwable t) {
                if (!dryRun && appliedOps.length() > 0) {
                    appendState(name, appliedOps, System.currentTimeMillis());
                }
                throw new ControlException(ControlException.INTERNAL_ERROR,
                        "op " + i + " (" + type + "): " + t.getClass().getSimpleName() + ": " + t.getMessage());
            }
        }
        long now = System.currentTimeMillis();
        if (!dryRun && appliedOps.length() > 0) {
            appendState(name, appliedOps, now);
        }
        JSONObject out = new JSONObject();
        put(out, "name", name);
        put(out, "dryRun", dryRun);
        put(out, "ok", true);
        put(out, "ops", opLog);
        put(out, "applied", dryRun ? 0 : appliedOps.length());
        put(out, "elapsedMs", now - started);
        if (!dryRun) {
            put(out, "stateFile", stateFile(name).getAbsolutePath());
        }
        JSONObject extra = new JSONObject();
        put(extra, "patch", name);
        put(extra, "dryRun", dryRun);
        put(extra, "ops", appliedOps.length());
        VirtualRootEvents.record("patch.apply", defaultGuest, (dryRun ? "dry-run " : "applied ") + name
                + " ops=" + appliedOps.length(), extra);
        return out;
    }

    private static JSONObject applyOne(JSONObject op, String type, String defaultGuest, int defaultUserId,
                                       boolean dryRun) throws Exception {
        if ("memWrite".equals(type)) {
            return applyMemWrite(op, defaultGuest, dryRun);
        }
        if ("fsWrite".equals(type)) {
            return applyFsWrite(op, defaultGuest, defaultUserId, dryRun);
        }
        if ("fsDelete".equals(type)) {
            return applyFsDelete(op, defaultGuest, defaultUserId, dryRun);
        }
        throw ControlException.invalid("unsupported op type: " + type);
    }

    private static JSONObject applyMemWrite(JSONObject op, String defaultGuest, boolean dryRun) throws Exception {
        long addr = parseLong(op.optString("address", op.optString("addr", "")), -1L);
        if (addr < 0L) {
            throw ControlException.invalid("invalid address");
        }
        String data = hexData(op);
        String guard = normalizeHex(op.optString("guard", ""));
        if (data.isEmpty() || guard.isEmpty()) {
            throw ControlException.invalid("memWrite requires hex value/data and guard");
        }
        if ((data.length() & 1) != 0 || (guard.length() & 1) != 0) {
            throw ControlException.invalid("memWrite hex strings must have an even length");
        }
        if (data.length() != guard.length()) {
            throw ControlException.invalid("guard length must equal value length");
        }
        JSONObject target = new JSONObject();
        if (op.optInt("pid", -1) > 0) {
            put(target, "pid", op.optInt("pid", -1));
        } else {
            String pkg = op.optString("package", defaultGuest);
            if (pkg == null || pkg.trim().isEmpty()) {
                throw ControlException.invalid("memWrite requires pid or package/guest");
            }
            put(target, "package", pkg.trim());
            put(target, "process", op.optString("process", ""));
        }
        int pid = ControlApi.targetPid(target);
        int len = data.length() / 2;
        JSONObject readParams = new JSONObject();
        put(readParams, "pid", pid);
        put(readParams, "addr", Long.valueOf(addr));
        put(readParams, "length", len);
        put(readParams, "live", true);
        if (dryRun) {
            JSONObject current = ControlApi.dispatch("mem.read", readParams);
            String curHex = current.optString("data", "").toLowerCase();
            JSONObject out = new JSONObject();
            put(out, "dryRun", true);
            put(out, "pid", pid);
            put(out, "address", "0x" + Long.toHexString(addr));
            put(out, "current", curHex);
            put(out, "wouldApply", curHex.equals(guard));
            put(out, "length", len);
            return out;
        }
        JSONObject writeParams = new JSONObject();
        put(writeParams, "pid", pid);
        put(writeParams, "addr", Long.valueOf(addr));
        put(writeParams, "data", data);
        put(writeParams, "guard", guard);
        put(writeParams, "confirm", "CONFIRM_WRITE");
        JSONObject res = ControlApi.dispatch("mem.write", writeParams);
        String before = res.optString("before", guard).toLowerCase();
        String after = res.optString("after", data).toLowerCase();
        JSONObject out = new JSONObject();
        put(out, "pid", pid);
        put(out, "address", "0x" + Long.toHexString(addr));
        put(out, "length", len);
        put(out, "before", before);
        put(out, "after", after);
        put(out, "verified", res.optBoolean("verified", false));
        JSONObject state = new JSONObject();
        put(state, "type", "memWrite");
        put(state, "pid", pid);
        put(state, "addr", addr);
        put(state, "address", "0x" + Long.toHexString(addr));
        put(state, "before", before);
        put(state, "after", after);
        put(state, "appliedAt", System.currentTimeMillis());
        put(out, "_state", state);
        return out;
    }

    private static JSONObject applyFsWrite(JSONObject op, String defaultGuest, int defaultUserId, boolean dryRun)
            throws Exception {
        JSONObject fs = fsParamsForOp(op, defaultGuest, defaultUserId);
        byte[] data = fsWriteData(op);
        VirtualRootFs.Resolved r = VirtualRootFs.resolve(fs);
        if (r.real.exists() && r.real.isDirectory()) {
            throw ControlException.invalid("target is a directory: " + r.virtualPath);
        }
        boolean existed = r.real.isFile();
        String originalBase64 = null;
        boolean revertible = true;
        if (existed) {
            if (r.real.length() <= MAX_BACKUP_BYTES) {
                originalBase64 = Base64.encodeToString(readFileBytes(r.real), Base64.NO_WRAP);
            } else {
                revertible = false;
            }
        }
        if (dryRun) {
            JSONObject out = new JSONObject();
            put(out, "dryRun", true);
            put(out, "path", r.virtualPath);
            put(out, "realPath", r.real.getAbsolutePath());
            put(out, "existed", existed);
            put(out, "bytes", data.length);
            put(out, "revertible", revertible);
            return out;
        }
        JSONObject writeParams = copyParams(fs);
        put(writeParams, "data", Base64.encodeToString(data, Base64.NO_WRAP));
        put(writeParams, "truncate", true);
        put(writeParams, "createParents", true);
        JSONObject res = ControlApi.dispatch("fs.write", writeParams);
        JSONObject out = new JSONObject();
        put(out, "path", r.virtualPath);
        put(out, "realPath", r.real.getAbsolutePath());
        put(out, "existed", existed);
        put(out, "bytesWritten", data.length);
        put(out, "revertible", revertible);
        JSONObject state = new JSONObject();
        put(state, "type", "fsWrite");
        put(state, "target", fs);
        put(state, "path", r.virtualPath);
        put(state, "realPath", r.real.getAbsolutePath());
        put(state, "existed", existed);
        put(state, "revertible", revertible);
        if (originalBase64 != null) {
            put(state, "originalBase64", originalBase64);
        }
        put(state, "appliedAt", System.currentTimeMillis());
        put(out, "_state", state);
        return out;
    }

    private static JSONObject applyFsDelete(JSONObject op, String defaultGuest, int defaultUserId, boolean dryRun)
            throws Exception {
        JSONObject fs = fsParamsForOp(op, defaultGuest, defaultUserId);
        VirtualRootFs.Resolved r = VirtualRootFs.resolve(fs);
        if (!r.real.exists()) {
            throw ControlException.notFound("not found: " + r.virtualPath);
        }
        if (r.real.equals(r.root)) {
            throw ControlException.invalid("refusing to delete guest root");
        }
        boolean wasDirectory = r.real.isDirectory();
        String originalBase64 = null;
        boolean revertible = true;
        if (wasDirectory) {
            revertible = false;
        } else if (r.real.length() <= MAX_BACKUP_BYTES) {
            originalBase64 = Base64.encodeToString(readFileBytes(r.real), Base64.NO_WRAP);
        } else {
            revertible = false;
        }
        boolean recursive = op.optBoolean("recursive", false);
        if (wasDirectory && !recursive) {
            File[] children = r.real.listFiles();
            if (children != null && children.length > 0) {
                throw ControlException.invalid("directory not empty (pass recursive=true): " + r.virtualPath);
            }
        }
        if (dryRun) {
            JSONObject out = new JSONObject();
            put(out, "dryRun", true);
            put(out, "path", r.virtualPath);
            put(out, "realPath", r.real.getAbsolutePath());
            put(out, "wasDirectory", wasDirectory);
            put(out, "revertible", revertible);
            return out;
        }
        JSONObject delParams = copyParams(fs);
        put(delParams, "recursive", recursive);
        ControlApi.dispatch("fs.delete", delParams);
        JSONObject out = new JSONObject();
        put(out, "path", r.virtualPath);
        put(out, "realPath", r.real.getAbsolutePath());
        put(out, "deleted", true);
        put(out, "wasDirectory", wasDirectory);
        put(out, "revertible", revertible);
        JSONObject state = new JSONObject();
        put(state, "type", "fsDelete");
        put(state, "target", fs);
        put(state, "path", r.virtualPath);
        put(state, "realPath", r.real.getAbsolutePath());
        put(state, "existed", true);
        put(state, "wasDirectory", wasDirectory);
        put(state, "revertible", revertible);
        if (originalBase64 != null) {
            put(state, "originalBase64", originalBase64);
        }
        put(state, "appliedAt", System.currentTimeMillis());
        put(out, "_state", state);
        return out;
    }

    // ---------------------------------------------------------------------------------------
    // Revert
    // ---------------------------------------------------------------------------------------

    private static JSONObject revert(JSONObject params) throws ControlException {
        String name = VirtualRootScripts.validateName(params == null ? "" : params.optString("name", ""));
        File sf = stateFile(name);
        if (!sf.isFile()) {
            throw ControlException.notFound("no applied state for patch: " + name);
        }
        JSONObject state = readJson(sf, "state");
        JSONArray ops = state.optJSONArray("ops");
        JSONArray results = new JSONArray();
        List<JSONObject> failedStates = new ArrayList<>();
        if (ops != null) {
            for (int i = ops.length() - 1; i >= 0; i--) {
                JSONObject st = ops.optJSONObject(i);
                if (st == null) {
                    continue;
                }
                JSONObject res = new JSONObject();
                put(res, "index", i);
                put(res, "type", st.optString("type", ""));
                try {
                    if ("memWrite".equals(st.optString("type", ""))) {
                        revertMem(st, res, failedStates);
                    } else if ("fsWrite".equals(st.optString("type", ""))
                            || "fsDelete".equals(st.optString("type", ""))) {
                        revertFs(st, res, failedStates);
                    } else {
                        put(res, "skipped", true);
                        put(res, "reason", "unknown op type");
                    }
                } catch (ControlException e) {
                    put(res, "ok", false);
                    put(res, "error", e.getMessage());
                    failedStates.add(st);
                } catch (Throwable t) {
                    put(res, "ok", false);
                    put(res, "error", t.getClass().getSimpleName() + ": " + t.getMessage());
                    failedStates.add(st);
                }
                results.put(res);
            }
        }
        boolean complete = failedStates.isEmpty();
        if (complete) {
            //noinspection ResultOfMethodCallIgnored
            sf.delete();
        } else {
            JSONArray remaining = new JSONArray();
            for (int i = failedStates.size() - 1; i >= 0; i--) {
                remaining.put(failedStates.get(i));
            }
            writeState(name, remaining, System.currentTimeMillis());
        }
        JSONObject out = new JSONObject();
        put(out, "name", name);
        put(out, "ok", complete);
        put(out, "complete", complete);
        put(out, "results", results);
        if (complete) {
            put(out, "stateRemoved", true);
        }
        JSONObject extra = new JSONObject();
        put(extra, "patch", name);
        put(extra, "complete", complete);
        VirtualRootEvents.record("patch.revert", "", (complete ? "reverted " : "partial revert ") + name, extra);
        return out;
    }

    private static void revertMem(JSONObject st, JSONObject res, List<JSONObject> failedStates) throws ControlException {
        int pid = st.optInt("pid", -1);
        long addr = st.optLong("addr", -1L);
        String before = st.optString("before", "").toLowerCase();
        if (pid <= 0 || addr < 0L || before.isEmpty() || (before.length() & 1) != 0) {
            put(res, "skipped", true);
            put(res, "reason", "invalid state entry");
            return;
        }
        if (!new File("/proc/" + pid).exists()) {
            put(res, "skipped", true);
            put(res, "reason", "process " + pid + " is no longer running");
            return;
        }
        int len = before.length() / 2;
        JSONObject readParams = new JSONObject();
        put(readParams, "pid", pid);
        put(readParams, "addr", Long.valueOf(addr));
        put(readParams, "length", len);
        put(readParams, "live", true);
        JSONObject current = ControlApi.dispatch("mem.read", readParams);
        String curHex = current.optString("data", "").toLowerCase();
        if (curHex.length() != before.length()) {
            throw new ControlException(ControlException.GUEST_ERROR,
                    "unable to read " + len + " bytes at 0x" + Long.toHexString(addr) + " in pid " + pid);
        }
        JSONObject writeParams = new JSONObject();
        put(writeParams, "pid", pid);
        put(writeParams, "addr", Long.valueOf(addr));
        put(writeParams, "data", before);
        put(writeParams, "guard", curHex);
        put(writeParams, "confirm", "CONFIRM_WRITE");
        JSONObject written = ControlApi.dispatch("mem.write", writeParams);
        put(res, "ok", true);
        put(res, "pid", pid);
        put(res, "address", "0x" + Long.toHexString(addr));
        put(res, "before", curHex);
        put(res, "restored", written.optString("after", before));
        put(res, "verified", written.optBoolean("verified", false));
    }

    private static void revertFs(JSONObject st, JSONObject res, List<JSONObject> failedStates) throws ControlException {
        String type = st.optString("type", "");
        JSONObject target = st.optJSONObject("target");
        if (target == null) {
            put(res, "skipped", true);
            put(res, "reason", "missing target");
            return;
        }
        boolean existed = st.optBoolean("existed", false);
        String originalBase64 = st.optString("originalBase64", "");
        boolean wasDirectory = st.optBoolean("wasDirectory", false);
        if (wasDirectory) {
            put(res, "skipped", true);
            put(res, "reason", "directory deletion cannot be reverted");
            return;
        }
        if ("fsWrite".equals(type)) {
            if (!originalBase64.isEmpty()) {
                JSONObject writeParams = copyParams(target);
                put(writeParams, "data", originalBase64);
                put(writeParams, "truncate", true);
                put(writeParams, "createParents", true);
                ControlApi.dispatch("fs.write", writeParams);
                put(res, "ok", true);
                put(res, "restored", st.optString("path", st.optString("realPath", "")));
                return;
            }
            if (!existed) {
                JSONObject delParams = copyParams(target);
                try {
                    ControlApi.dispatch("fs.delete", delParams);
                } catch (ControlException e) {
                    if (e.code != ControlException.NOT_FOUND) {
                        throw e;
                    }
                }
                put(res, "ok", true);
                put(res, "removed", st.optString("path", st.optString("realPath", "")));
                return;
            }
            put(res, "skipped", true);
            put(res, "reason", "no backup available (file was larger than " + MAX_BACKUP_BYTES + " bytes)");
            return;
        }
        // fsDelete
        if (!originalBase64.isEmpty()) {
            JSONObject writeParams = copyParams(target);
            put(writeParams, "data", originalBase64);
            put(writeParams, "truncate", true);
            put(writeParams, "createParents", true);
            ControlApi.dispatch("fs.write", writeParams);
            put(res, "ok", true);
            put(res, "restored", st.optString("path", st.optString("realPath", "")));
            return;
        }
        put(res, "skipped", true);
        put(res, "reason", "no backup available");
    }

    // ---------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------

    private static void writeState(String name, JSONArray ops, long updatedAt) {
        try {
            JSONObject state = new JSONObject();
            put(state, "name", name);
            put(state, "updatedAt", updatedAt);
            put(state, "ops", ops);
            VirtualRootDebugMailbox.writeAtomic(stateFile(name), state.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
    }

    /**
     * Appends newly applied ops to any existing state so that reverting a patch that was applied
     * multiple times unwinds every write in reverse order (and still restores the original bytes).
     */
    private static void appendState(String name, JSONArray newOps, long updatedAt) {
        JSONArray merged = new JSONArray();
        try {
            File sf = stateFile(name);
            if (sf.isFile()) {
                JSONObject existing = new JSONObject(VirtualRootDebugMailbox.readText(sf));
                JSONArray prev = existing.optJSONArray("ops");
                if (prev != null) {
                    for (int i = 0; i < prev.length(); i++) {
                        merged.put(prev.opt(i));
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        for (int i = 0; i < newOps.length(); i++) {
            merged.put(newOps.opt(i));
        }
        writeState(name, merged, updatedAt);
    }

    private static JSONObject fsParamsForOp(JSONObject op, String defaultGuest, int defaultUserId) {
        JSONObject p = new JSONObject();
        JSONObject target = op.optJSONObject("target");
        if (target != null) {
            Iterator<String> keys = target.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                put(p, key, target.opt(key));
            }
        }
        String path = p.optString("path", op.optString("path", ""));
        if (!p.has("path")) {
            put(p, "path", path);
        }
        if (!p.has("package") && op.has("package")) {
            put(p, "package", op.optString("package", ""));
        }
        if (!p.has("package") && !path.startsWith("/") && defaultGuest != null && !defaultGuest.trim().isEmpty()) {
            put(p, "package", defaultGuest.trim());
        }
        if (!p.has("userId")) {
            put(p, "userId", op.has("userId") ? op.optInt("userId", defaultUserId) : defaultUserId);
        }
        if (!p.has("scope")) {
            put(p, "scope", op.optString("scope", "data"));
        }
        return p;
    }

    private static JSONObject copyParams(JSONObject src) throws ControlException {
        try {
            return new JSONObject(src.toString());
        } catch (Throwable t) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "cannot copy params: " + t.getMessage());
        }
    }

    private static byte[] fsWriteData(JSONObject op) throws ControlException {
        if (op.has("text") && !op.isNull("text")) {
            return op.optString("text", "").getBytes(StandardCharsets.UTF_8);
        }
        String data = op.optString("data", "");
        try {
            return Base64.decode(data, Base64.DEFAULT);
        } catch (Throwable t) {
            throw ControlException.invalid("fsWrite data is not valid base64 (use text for plain strings)");
        }
    }

    private static String hexData(JSONObject op) {
        if (op.has("value") && !op.isNull("value")) {
            return normalizeHex(stringify(op.opt("value")));
        }
        return normalizeHex(op.optString("data", ""));
    }

    private static String normalizeHex(String value) {
        if (value == null) {
            return "";
        }
        String s = value.trim().toLowerCase();
        if (s.startsWith("0x")) {
            s = s.substring(2);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ' ' || c == ':' || c == '_' || c == '-') {
                continue;
            }
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) {
                return "";
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static long parseLong(String text, long def) {
        if (text == null) {
            return def;
        }
        String t = text.trim();
        if (t.isEmpty()) {
            return def;
        }
        try {
            if (t.startsWith("0x") || t.startsWith("0X")) {
                return new BigInteger(t.substring(2), 16).longValue();
            }
            return Long.parseLong(t);
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static byte[] readFileBytes(File file) throws Exception {
        long len = file.length();
        if (len > MAX_BACKUP_BYTES) {
            throw new ControlException(ControlException.INVALID_PARAMS, "file too large to back up: " + len);
        }
        byte[] data = new byte[(int) len];
        FileInputStream in = null;
        try {
            in = new FileInputStream(file);
            int off = 0;
            while (off < data.length) {
                int n = in.read(data, off, data.length - off);
                if (n < 0) {
                    break;
                }
                off += n;
            }
            if (off != data.length) {
                byte[] trimmed = new byte[off];
                System.arraycopy(data, 0, trimmed, 0, off);
                return trimmed;
            }
            return data;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String stringify(Object value) {
        if (value == null || value == JSONObject.NULL) {
            return "";
        }
        if (value instanceof String) {
            return (String) value;
        }
        return String.valueOf(value);
    }

    private static void put(JSONObject o, String key, Object value) {
        try {
            o.put(key, value);
        } catch (Throwable ignored) {
        }
    }
}
