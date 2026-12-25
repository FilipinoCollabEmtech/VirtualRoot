package top.niunaijun.blackbox.fake.control;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.BufferedReader;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;

import top.niunaijun.blackbox.fake.debug.VirtualRootDebugMailbox;

/**
 * Host-side automation scripts for the control API ({@code script.*}).
 *
 * <p>Scripts are JSON documents stored in {@code <files>/vr-debug/scripts/<name>.json} with a
 * {@code steps} array. Supported step ops:</p>
 * <ul>
 *   <li>{@code call} - invoke another control RPC method ({@code method}, {@code params},
 *       optional {@code save}, {@code allowFail}); results are stored as variables.</li>
 *   <li>{@code set} - assign a variable ({@code name}, {@code value}).</li>
 *   <li>{@code log} - append a message to the run log and observability events.</li>
 *   <li>{@code sleep} - pause for {@code ms} (max 60 s per step).</li>
 *   <li>{@code if} - conditional {@code then}/{@code else} step arrays using {@code left},
 *       {@code cmp} (eq, ne, gt, lt, ge, le, contains, startsWith, endsWith, exists, truthy),
 *       {@code right}.</li>
 *   <li>{@code loop} - repeat {@code steps} up to {@code count} or while the {@code while}
 *       condition holds ({@code maxIterations}, {@code intervalMs}).</li>
 *   <li>{@code fail} - abort with {@code message}.</li>
 * </ul>
 *
 * <p>Strings may reference variables as {@code {{name}}} or {@code {{name.path.to.value}}}.
 * Every {@code call} is dispatched through {@link ControlApi#dispatch}, so read-only and
 * memory-write gating apply to each step; scripts may not call {@code config.set},
 * {@code script.run} or mutate stored scripts/triggers.</p>
 */
public final class VirtualRootScripts {
    private static final int MAX_SCRIPT_BYTES = 512 * 1024;
    private static final int DEFAULT_MAX_STEPS = 500;
    private static final int HARD_MAX_STEPS = 5000;
    private static final long DEFAULT_TIMEOUT_MS = 120000L;
    private static final long MAX_TIMEOUT_MS = 300000L;
    private static final int RUNS_CAPACITY = 50;

    private static final Object RUNS_LOCK = new Object();
    private static final ArrayDeque<JSONObject> RUNS = new ArrayDeque<>();
    private static long sRunSeq = 0L;

    private VirtualRootScripts() {
    }

    // ---------------------------------------------------------------------------------------
    // Storage
    // ---------------------------------------------------------------------------------------

    static File getScriptsDir() {
        File dir = VirtualRootDebugMailbox.getDebugDir();
        if (dir == null) {
            return null;
        }
        return new File(dir, "scripts");
    }

    static File ensureDir(File dir) throws ControlException {
        if (dir == null) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "debug directory unavailable");
        }
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "cannot create directory: " + dir);
        }
        return dir;
    }

    public static String validateName(String name) throws ControlException {
        if (name == null) {
            throw ControlException.invalid("name is required");
        }
        String n = name.trim();
        if (n.isEmpty() || n.length() > 64) {
            throw ControlException.invalid("name must be 1-64 characters");
        }
        char first = n.charAt(0);
        if (!((first >= 'a' && first <= 'z') || (first >= 'A' && first <= 'Z') || (first >= '0' && first <= '9'))) {
            throw ControlException.invalid("name must start with a letter or digit");
        }
        for (int i = 0; i < n.length(); i++) {
            char ch = n.charAt(i);
            boolean ok = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9') || ch == '.' || ch == '_' || ch == '-';
            if (!ok) {
                throw ControlException.invalid("name contains unsupported characters");
            }
        }
        if (n.contains("..")) {
            throw ControlException.invalid("name must not contain '..'");
        }
        return n;
    }

    private static File scriptFile(String name) throws ControlException {
        File dir = ensureDir(getScriptsDir());
        return new File(dir, validateName(name) + ".json");
    }

    private static JSONObject readJson(File file) throws ControlException {
        if (file == null || !file.isFile()) {
            throw ControlException.notFound("script not found: " + (file == null ? "" : file.getName()));
        }
        if (file.length() > MAX_SCRIPT_BYTES) {
            throw ControlException.invalid("script file too large: " + file.length());
        }
        String text = VirtualRootDebugMailbox.readText(file);
        if (text == null || text.trim().isEmpty()) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "script file is empty: " + file.getName());
        }
        try {
            return new JSONObject(text);
        } catch (Throwable t) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "invalid script JSON: " + t.getMessage());
        }
    }

    // ---------------------------------------------------------------------------------------
    // API
    // ---------------------------------------------------------------------------------------

    public static JSONObject handle(String method, JSONObject params) throws ControlException {
        if ("script.list".equals(method)) {
            return list();
        }
        if ("script.get".equals(method)) {
            return get(params);
        }
        if ("script.save".equals(method)) {
            return save(params);
        }
        if ("script.delete".equals(method)) {
            return delete(params);
        }
        if ("script.run".equals(method)) {
            return runInternal(params, false);
        }
        if ("script.runs".equals(method)) {
            return runs(params);
        }
        throw new ControlException(ControlException.METHOD_NOT_FOUND, "unknown method: " + method);
    }

    private static JSONObject list() throws ControlException {
        JSONArray arr = new JSONArray();
        File dir = getScriptsDir();
        if (dir != null && dir.isDirectory()) {
            File[] files = dir.listFiles();
            List<File> sorted = new ArrayList<>();
            if (files != null) {
                for (File f : files) {
                    if (f != null && f.isFile() && f.getName().endsWith(".json")) {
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
                    JSONObject doc = readJson(f);
                    put(item, "name", doc.optString("name", f.getName().substring(0, f.getName().length() - 5)));
                    put(item, "description", doc.optString("description", ""));
                    put(item, "stepCount", doc.optJSONArray("steps") == null ? 0 : doc.optJSONArray("steps").length());
                    put(item, "updatedAt", doc.optLong("updatedAt", 0L));
                    put(item, "mtime", f.lastModified());
                    put(item, "size", f.length());
                } catch (Throwable t) {
                    put(item, "name", f.getName().substring(0, f.getName().length() - 5));
                    put(item, "error", String.valueOf(t.getMessage()));
                }
                arr.put(item);
            }
        }
        JSONObject o = new JSONObject();
        put(o, "scripts", arr);
        put(o, "count", arr.length());
        return o;
    }

    private static JSONObject get(JSONObject params) throws ControlException {
        String name = validateName(params == null ? "" : params.optString("name", ""));
        return readJson(scriptFile(name));
    }

    private static JSONObject save(JSONObject params) throws ControlException {
        String name = validateName(params == null ? "" : params.optString("name", ""));
        JSONArray steps = params == null ? null : params.optJSONArray("steps");
        if (steps == null) {
            throw ControlException.invalid("steps array is required");
        }
        validateSteps(steps, 0);
        File file = scriptFile(name);
        if (file.exists() && !params.optBoolean("overwrite", true)) {
            throw ControlException.invalid("script already exists: " + name + " (pass overwrite=true)");
        }
        JSONObject doc = new JSONObject();
        long now = System.currentTimeMillis();
        put(doc, "name", name);
        put(doc, "description", params.optString("description", ""));
        put(doc, "steps", steps);
        put(doc, "updatedAt", now);
        put(doc, "createdAt", file.exists() ? readJson(file).optLong("createdAt", now) : now);
        if (!VirtualRootDebugMailbox.writeAtomic(file, doc.toString().getBytes(StandardCharsets.UTF_8))) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "failed to write script: " + name);
        }
        VirtualRootEvents.record("script.save", "", "saved script " + name + " (" + steps.length() + " steps)");
        return doc;
    }

    private static JSONObject delete(JSONObject params) throws ControlException {
        String name = validateName(params == null ? "" : params.optString("name", ""));
        File file = scriptFile(name);
        if (!file.exists()) {
            throw ControlException.notFound("script not found: " + name);
        }
        if (!file.delete()) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "failed to delete script: " + name);
        }
        JSONObject o = new JSONObject();
        put(o, "name", name);
        put(o, "deleted", true);
        VirtualRootEvents.record("script.delete", "", "deleted script " + name);
        return o;
    }

    private static JSONObject runs(JSONObject params) {
        int limit = params == null ? 20 : params.optInt("limit", 20);
        limit = Math.max(1, Math.min(limit, RUNS_CAPACITY));
        JSONArray arr = new JSONArray();
        synchronized (RUNS_LOCK) {
            int skip = Math.max(0, RUNS.size() - limit);
            int i = 0;
            for (JSONObject r : RUNS) {
                if (i++ >= skip) {
                    arr.put(r);
                }
            }
        }
        JSONObject o = new JSONObject();
        put(o, "runs", arr);
        put(o, "returned", arr.length());
        return o;
    }

    // ---------------------------------------------------------------------------------------
    // Validation
    // ---------------------------------------------------------------------------------------

    private static void validateSteps(JSONArray steps, int depth) throws ControlException {
        if (depth > 8) {
            throw ControlException.invalid("script nesting too deep");
        }
        for (int i = 0; i < steps.length(); i++) {
            Object item = steps.opt(i);
            if (!(item instanceof JSONObject)) {
                throw ControlException.invalid("step " + i + " must be an object");
            }
            JSONObject step = (JSONObject) item;
            String op = step.optString("op", "");
            if ("call".equals(op)) {
                if (step.optString("method", "").trim().isEmpty()) {
                    throw ControlException.invalid("step " + i + ": call requires method");
                }
            } else if ("set".equals(op)) {
                if (step.optString("name", "").trim().isEmpty()) {
                    throw ControlException.invalid("step " + i + ": set requires name");
                }
            } else if ("log".equals(op) || "fail".equals(op)) {
                // free-form message
            } else if ("sleep".equals(op)) {
                if (step.optLong("ms", 0L) < 0L) {
                    throw ControlException.invalid("step " + i + ": sleep ms must be >= 0");
                }
            } else if ("if".equals(op)) {
                JSONArray thenSteps = step.optJSONArray("then");
                if (thenSteps != null) {
                    validateSteps(thenSteps, depth + 1);
                }
                JSONArray elseSteps = step.optJSONArray("else");
                if (elseSteps != null) {
                    validateSteps(elseSteps, depth + 1);
                }
            } else if ("loop".equals(op)) {
                JSONArray body = step.optJSONArray("steps");
                if (body == null) {
                    throw ControlException.invalid("step " + i + ": loop requires steps");
                }
                validateSteps(body, depth + 1);
            } else {
                throw ControlException.invalid("step " + i + ": unknown op '" + op + "'");
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Execution
    // ---------------------------------------------------------------------------------------

    private static final class ScriptError extends Exception {
        ScriptError(String message) {
            super(message);
        }
    }

    private static final class Ctx {
        final JSONObject vars = new JSONObject();
        final JSONArray log = new JSONArray();
        long deadline;
        long startedAt;
        int maxSteps = DEFAULT_MAX_STEPS;
        int usedSteps = 0;
        boolean dryRun = false;
        boolean full = false;
        boolean fromTrigger = false;
        String name = "";

        void checkDeadline() throws ScriptError {
            if (System.currentTimeMillis() > deadline) {
                throw new ScriptError("script timed out");
            }
        }
    }

    private static JSONObject runInternal(JSONObject params, boolean fromTrigger) throws ControlException {
        Ctx ctx = new Ctx();
        ctx.fromTrigger = fromTrigger;
        long timeoutMs = params == null ? DEFAULT_TIMEOUT_MS : params.optLong("timeoutMs", DEFAULT_TIMEOUT_MS);
        timeoutMs = Math.max(100L, Math.min(timeoutMs, MAX_TIMEOUT_MS));
        ctx.deadline = System.currentTimeMillis() + timeoutMs;
        ctx.startedAt = System.currentTimeMillis();
        ctx.maxSteps = Math.max(1, Math.min(params == null ? DEFAULT_MAX_STEPS : params.optInt("maxSteps", DEFAULT_MAX_STEPS), HARD_MAX_STEPS));
        ctx.dryRun = params != null && params.optBoolean("dryRun", false);
        ctx.full = params != null && params.optBoolean("full", false);

        JSONArray steps;
        if (params != null && params.has("name") && !params.isNull("name")
                && !params.optString("name", "").trim().isEmpty()) {
            String name = validateName(params.optString("name", ""));
            ctx.name = name;
            JSONObject doc = readJson(scriptFile(name));
            steps = doc.optJSONArray("steps");
            if (steps == null) {
                throw ControlException.invalid("script has no steps: " + name);
            }
        } else {
            steps = params == null ? null : params.optJSONArray("steps");
            if (steps == null) {
                throw ControlException.invalid("name (or inline steps) is required");
            }
            validateSteps(steps, 0);
            ctx.name = params.optString("label", "inline");
        }
        JSONObject initialVars = params == null ? null : params.optJSONObject("vars");
        if (initialVars != null) {
            copyInto(initialVars, ctx.vars);
        }
        JSONObject result = runSteps(ctx, steps, ctx.name, fromTrigger);
        result.remove("nonce");
        return result;
    }

    /**
     * Runs a trigger action specification ({@code {script: "name"}} or {@code {steps: [...]}})
     * with extra variables. Never throws: failures are reported in the returned object.
     */
    public static JSONObject runAction(JSONObject action, JSONObject extraVars, long timeoutMs) {
        try {
            JSONObject params = new JSONObject();
            if (action == null) {
                throw ControlException.invalid("action is required");
            }
            if (action.has("script") && !action.isNull("script")) {
                put(params, "name", action.optString("script", ""));
            } else if (action.has("steps")) {
                put(params, "steps", action.opt("steps"));
            } else {
                throw ControlException.invalid("action requires script or steps");
            }
            put(params, "label", action.optString("label", "trigger"));
            if (extraVars != null) {
                put(params, "vars", extraVars);
            }
            long t = timeoutMs > 0L ? timeoutMs : action.optLong("timeoutMs", DEFAULT_TIMEOUT_MS);
            put(params, "timeoutMs", t);
            if (action.has("maxSteps")) {
                put(params, "maxSteps", action.optInt("maxSteps", DEFAULT_MAX_STEPS));
            }
            return runInternal(params, true);
        } catch (ControlException e) {
            JSONObject err = new JSONObject();
            put(err, "ok", false);
            put(err, "error", e.getMessage());
            return err;
        } catch (Throwable t) {
            JSONObject err = new JSONObject();
            put(err, "ok", false);
            put(err, "error", t.getClass().getSimpleName() + ": " + t.getMessage());
            return err;
        }
    }

    private static JSONObject runSteps(Ctx ctx, JSONArray steps, String name, boolean fromTrigger) {
        String error = "";
        try {
            execSteps(steps, ctx, 0);
        } catch (ScriptError e) {
            error = e.getMessage() == null ? "script error" : e.getMessage();
        } catch (Throwable t) {
            error = t.getClass().getSimpleName() + ": " + t.getMessage();
        }
        long elapsed = System.currentTimeMillis() - ctx.startedAt;
        boolean ok = error.isEmpty();

        JSONObject out = new JSONObject();
        if (!ok && ctx.dryRun && error.startsWith("script timed out")) {
            // dry runs do not execute calls, so they cannot time out.
        }
        put(out, "runId", newRunId());
        put(out, "name", name == null ? "" : name);
        put(out, "ok", ok);
        put(out, "error", error);
        put(out, "startedAt", ctx.startedAt);
        put(out, "elapsedMs", elapsed);
        put(out, "dryRun", ctx.dryRun);
        put(out, "fromTrigger", fromTrigger);
        put(out, "stepsExecuted", ctx.log.length());
        put(out, "steps", ctx.log);
        put(out, "vars", sanitizeVars(ctx.vars, ctx.full));

        JSONObject summary = new JSONObject();
        put(summary, "runId", out.optString("runId", ""));
        put(summary, "name", out.optString("name", ""));
        put(summary, "ok", ok);
        put(summary, "error", error);
        put(summary, "startedAt", ctx.startedAt);
        put(summary, "elapsedMs", elapsed);
        put(summary, "steps", ctx.log.length());
        put(summary, "fromTrigger", fromTrigger);
        synchronized (RUNS_LOCK) {
            RUNS.addLast(summary);
            while (RUNS.size() > RUNS_CAPACITY) {
                RUNS.removeFirst();
            }
        }
        VirtualRootEvents.inc("scripts.runs");
        if (!ok) {
            VirtualRootEvents.inc("scripts.errors");
        }
        JSONObject extra = new JSONObject();
        put(extra, "runId", out.optString("runId", ""));
        put(extra, "script", out.optString("name", ""));
        put(extra, "ok", ok);
        put(extra, "steps", ctx.log.length());
        put(extra, "elapsedMs", elapsed);
        VirtualRootEvents.record("script.run", "", (ok ? "ok " : "failed ") + name
                + " steps=" + ctx.log.length() + " elapsedMs=" + elapsed
                + (ok ? "" : " error=" + error), extra);
        if (!ok) {
            // keep the error visible in the response; RPC itself succeeds with ok=false
        }
        return out;
    }

    private static String newRunId() {
        synchronized (RUNS_LOCK) {
            sRunSeq++;
            return "r" + sRunSeq + "-" + Long.toHexString(System.currentTimeMillis());
        }
    }

    private static void execSteps(JSONArray steps, Ctx ctx, int depth) throws ScriptError {
        if (depth > 12) {
            throw new ScriptError("nesting too deep");
        }
        if (steps == null) {
            return;
        }
        for (int i = 0; i < steps.length(); i++) {
            ctx.usedSteps++;
            if (ctx.usedSteps > ctx.maxSteps) {
                throw new ScriptError("maxSteps exceeded (" + ctx.maxSteps + ")");
            }
            ctx.checkDeadline();
            Object item = steps.opt(i);
            if (!(item instanceof JSONObject)) {
                throw new ScriptError("step " + i + " is not an object");
            }
            JSONObject step = (JSONObject) item;
            String op = step.optString("op", "");
            JSONObject entry = new JSONObject();
            put(entry, "index", ctx.log.length());
            put(entry, "op", op);
            put(entry, "ok", true);
            ctx.log.put(entry);
            long t0 = System.currentTimeMillis();
            try {
                Object result = executeOp(op, step, ctx, depth, entry);
                if (result != null) {
                    put(entry, "result", result);
                }
            } catch (ScriptError e) {
                put(entry, "ok", false);
                put(entry, "error", e.getMessage() == null ? "script error" : e.getMessage());
                throw e;
            } catch (Throwable t) {
                String msg = t.getClass().getSimpleName() + ": " + t.getMessage();
                put(entry, "ok", false);
                put(entry, "error", msg);
                throw new ScriptError(msg);
            } finally {
                put(entry, "elapsedMs", System.currentTimeMillis() - t0);
            }
        }
    }

    private static Object executeOp(String op, JSONObject step, Ctx ctx, int depth, JSONObject entry) throws Exception {
        if ("call".equals(op)) {
            return opCall(step, ctx, entry);
        }
        if ("log".equals(op)) {
            String message = stringify(substValue(step.opt("message"), ctx.vars));
            put(entry, "message", message);
            if (!ctx.dryRun) {
                VirtualRootEvents.record("script.log", "", (ctx.name.isEmpty() ? "" : ctx.name + ": ") + message);
            }
            return null;
        }
        if ("sleep".equals(op)) {
            long ms = Math.max(0L, Math.min(step.optLong("ms", 0L), 60000L));
            put(entry, "ms", ms);
            if (!ctx.dryRun && ms > 0L) {
                long remaining = ctx.deadline - System.currentTimeMillis();
                if (remaining <= 0L) {
                    throw new ScriptError("script timed out");
                }
                Thread.sleep(Math.min(ms, remaining));
                ctx.checkDeadline();
            }
            return null;
        }
        if ("set".equals(op)) {
            String name = step.optString("name", "").trim();
            if (name.isEmpty()) {
                throw new ScriptError("set requires name");
            }
            Object value = substValue(step.opt("value"), ctx.vars);
            ctx.vars.put(name, value == null ? JSONObject.NULL : value);
            put(entry, "name", name);
            return null;
        }
        if ("if".equals(op)) {
            boolean cond = evalCondition(step, ctx.vars);
            put(entry, "condition", cond);
            JSONArray branch = cond ? step.optJSONArray("then") : step.optJSONArray("else");
            if (branch != null) {
                execSteps(branch, ctx, depth + 1);
            }
            return null;
        }
        if ("loop".equals(op)) {
            return opLoop(step, ctx, depth, entry);
        }
        if ("fail".equals(op)) {
            String message = stringify(substValue(step.opt("message"), ctx.vars));
            throw new ScriptError(message.isEmpty() ? "script failed" : message);
        }
        throw new ScriptError("unknown op '" + op + "'");
    }

    private static Object opCall(JSONObject step, Ctx ctx, JSONObject entry) throws ScriptError {
        String method = stringify(substValue(step.opt("method"), ctx.vars)).trim();
        put(entry, "method", method);
        if (method.isEmpty()) {
            throw new ScriptError("call requires method");
        }
        if (!isMethodAllowed(method)) {
            throw new ScriptError("scripts may not call " + method);
        }
        Object rawParams = substValue(step.opt("params"), ctx.vars);
        JSONObject callParams;
        if (rawParams instanceof JSONObject) {
            callParams = (JSONObject) rawParams;
        } else {
            callParams = new JSONObject();
        }
        String save = step.optString("save", "").trim();
        if (ctx.dryRun) {
            JSONObject dry = new JSONObject();
            put(dry, "dryRun", true);
            put(dry, "method", method);
            put(dry, "params", callParams);
            if (!save.isEmpty()) {
                put(ctx.vars, save, dry);
            }
            return dry;
        }
        boolean allowFail = step.optBoolean("allowFail", false);
        try {
            JSONObject result = ControlApi.dispatch(method, callParams);
            if (!save.isEmpty()) {
                put(ctx.vars, save, result);
            }
            return summarizeResult(result, ctx.full);
        } catch (ControlException e) {
            String msg = "error " + e.code + ": " + e.getMessage();
            if (allowFail) {
                put(entry, "ok", false);
                put(entry, "error", msg);
                put(entry, "allowedFailure", true);
                if (!save.isEmpty()) {
                    JSONObject errObj = new JSONObject();
                    put(errObj, "error", e.getMessage());
                    put(errObj, "code", e.code);
                    put(ctx.vars, save, errObj);
                }
                return null;
            }
            throw new ScriptError(msg);
        }
    }

    private static Object opLoop(JSONObject step, Ctx ctx, int depth, JSONObject entry) throws Exception {
        int count = step.has("count") ? step.optInt("count", -1) : -1;
        JSONObject whileCond = step.optJSONObject("while");
        int maxIterations = step.optInt("maxIterations", count >= 0 ? count : 100);
        maxIterations = Math.max(1, Math.min(maxIterations, 10000));
        long intervalMs = Math.max(0L, Math.min(step.optLong("intervalMs", 0L), 60000L));
        JSONArray body = step.optJSONArray("steps");
        if (body == null) {
            throw new ScriptError("loop requires steps");
        }
        int iterations = 0;
        while (true) {
            ctx.checkDeadline();
            if (count >= 0 && iterations >= count) {
                break;
            }
            if (whileCond != null && !evalCondition(whileCond, ctx.vars)) {
                break;
            }
            if (iterations >= maxIterations) {
                throw new ScriptError("loop exceeded maxIterations (" + maxIterations + ")");
            }
            execSteps(body, ctx, depth + 1);
            iterations++;
            if (intervalMs > 0L && !ctx.dryRun) {
                long remaining = ctx.deadline - System.currentTimeMillis();
                if (remaining <= 0L) {
                    throw new ScriptError("script timed out");
                }
                Thread.sleep(Math.min(intervalMs, remaining));
            }
        }
        put(entry, "iterations", iterations);
        return null;
    }

    private static boolean isMethodAllowed(String method) {
        if ("config.set".equals(method)) {
            return false;
        }
        if ("script.run".equals(method) || "script.save".equals(method) || "script.delete".equals(method)) {
            return false;
        }
        if (method.startsWith("trigger.") && !"trigger.list".equals(method) && !"trigger.get".equals(method)
                && !"trigger.runs".equals(method)) {
            return false;
        }
        if ("obs.events.clear".equals(method)) {
            return false;
        }
        return true;
    }

    // ---------------------------------------------------------------------------------------
    // Conditions & variable substitution
    // ---------------------------------------------------------------------------------------

    private static boolean evalCondition(JSONObject cond, JSONObject vars) {
        if (cond == null) {
            return false;
        }
        String left = stringify(substValue(cond.opt("left"), vars));
        String right = stringify(substValue(cond.opt("right"), vars));
        String cmp = cond.optString("cmp", cond.optString("op", "eq")).trim().toLowerCase();
        if ("==".equals(cmp)) {
            cmp = "eq";
        } else if ("!=".equals(cmp)) {
            cmp = "ne";
        } else if (">".equals(cmp)) {
            cmp = "gt";
        } else if ("<".equals(cmp)) {
            cmp = "lt";
        } else if (">=".equals(cmp)) {
            cmp = "ge";
        } else if ("<=".equals(cmp)) {
            cmp = "le";
        }
        if ("exists".equals(cmp)) {
            return !left.isEmpty() && !"false".equalsIgnoreCase(left) && !"null".equalsIgnoreCase(left);
        }
        if ("truthy".equals(cmp)) {
            return "true".equalsIgnoreCase(left) || "1".equals(left) || "yes".equalsIgnoreCase(left);
        }
        if ("contains".equals(cmp)) {
            return left.contains(right);
        }
        if ("startswith".equals(cmp)) {
            return left.startsWith(right);
        }
        if ("endswith".equals(cmp)) {
            return left.endsWith(right);
        }
        BigDecimal ln = parseNumber(left);
        BigDecimal rn = parseNumber(right);
        if (ln != null && rn != null) {
            int c = ln.compareTo(rn);
            if ("eq".equals(cmp)) {
                return c == 0;
            }
            if ("ne".equals(cmp)) {
                return c != 0;
            }
            if ("gt".equals(cmp)) {
                return c > 0;
            }
            if ("lt".equals(cmp)) {
                return c < 0;
            }
            if ("ge".equals(cmp)) {
                return c >= 0;
            }
            if ("le".equals(cmp)) {
                return c <= 0;
            }
        }
        int c = left.compareTo(right);
        if ("eq".equals(cmp)) {
            return c == 0;
        }
        if ("ne".equals(cmp)) {
            return c != 0;
        }
        if ("gt".equals(cmp)) {
            return c > 0;
        }
        if ("lt".equals(cmp)) {
            return c < 0;
        }
        if ("ge".equals(cmp)) {
            return c >= 0;
        }
        if ("le".equals(cmp)) {
            return c <= 0;
        }
        return false;
    }

    private static BigDecimal parseNumber(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        if (t.isEmpty()) {
            return null;
        }
        try {
            if (t.startsWith("0x") || t.startsWith("0X")) {
                return new BigDecimal(new BigInteger(t.substring(2), 16));
            }
            return new BigDecimal(t);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object substValue(Object value, JSONObject vars) {
        if (value == null || value == JSONObject.NULL) {
            return value;
        }
        if (value instanceof String) {
            return substString((String) value, vars);
        }
        if (value instanceof JSONObject) {
            JSONObject src = (JSONObject) value;
            JSONObject out = new JSONObject();
            Iterator<String> keys = src.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                try {
                    out.put(key, substValue(src.opt(key), vars));
                } catch (Throwable ignored) {
                }
            }
            return out;
        }
        if (value instanceof JSONArray) {
            JSONArray src = (JSONArray) value;
            JSONArray out = new JSONArray();
            for (int i = 0; i < src.length(); i++) {
                out.put(substValue(src.opt(i), vars));
            }
            return out;
        }
        return value;
    }

    private static Object substString(String text, JSONObject vars) {
        if (text == null || !text.contains("{{")) {
            return text;
        }
        String trimmed = text.trim();
        if (trimmed.startsWith("{{") && trimmed.endsWith("}}") && trimmed.indexOf("{{", 2) < 0) {
            String expr = trimmed.substring(2, trimmed.length() - 2).trim();
            Object raw = resolveVar(expr, vars);
            return raw == null ? "" : raw;
        }
        StringBuilder sb = new StringBuilder();
        int pos = 0;
        while (pos < text.length()) {
            int start = text.indexOf("{{", pos);
            if (start < 0) {
                sb.append(text.substring(pos));
                break;
            }
            int end = text.indexOf("}}", start + 2);
            if (end < 0) {
                sb.append(text.substring(pos));
                break;
            }
            sb.append(text, pos, start);
            String expr = text.substring(start + 2, end).trim();
            Object raw = resolveVar(expr, vars);
            sb.append(raw == null ? "" : stringify(raw));
            pos = end + 2;
        }
        return sb.toString();
    }

    private static Object resolveVar(String expr, JSONObject vars) {
        if (expr == null || expr.isEmpty() || vars == null) {
            return null;
        }
        String[] parts = expr.split("\\.");
        Object cur = vars.opt(parts[0]);
        if (cur == null || cur == JSONObject.NULL) {
            return null;
        }
        for (int i = 1; i < parts.length; i++) {
            if (cur instanceof JSONObject) {
                JSONObject o = (JSONObject) cur;
                if (!o.has(parts[i])) {
                    return null;
                }
                cur = o.opt(parts[i]);
            } else if (cur instanceof JSONArray) {
                try {
                    int idx = Integer.parseInt(parts[i]);
                    JSONArray arr = (JSONArray) cur;
                    if (idx < 0 || idx >= arr.length()) {
                        return null;
                    }
                    cur = arr.opt(idx);
                } catch (Throwable t) {
                    return null;
                }
            } else {
                return null;
            }
            if (cur == null || cur == JSONObject.NULL) {
                return null;
            }
        }
        return cur;
    }

    private static String stringify(Object value) {
        if (value == null || value == JSONObject.NULL) {
            return "";
        }
        if (value instanceof String) {
            return (String) value;
        }
        if (value instanceof Number || value instanceof Boolean) {
            return String.valueOf(value);
        }
        return value.toString();
    }

    // ---------------------------------------------------------------------------------------
    // Result helpers
    // ---------------------------------------------------------------------------------------

    private static Object summarizeResult(JSONObject result, boolean full) {
        if (result == null) {
            return new JSONObject();
        }
        String text = result.toString();
        if (full || text.length() <= 2000) {
            return result;
        }
        JSONObject preview = new JSONObject();
        put(preview, "truncated", true);
        put(preview, "chars", text.length());
        put(preview, "preview", text.substring(0, 1200));
        JSONArray keys = new JSONArray();
        Iterator<String> it = result.keys();
        while (it.hasNext()) {
            keys.put(it.next());
        }
        put(preview, "keys", keys);
        return preview;
    }

    private static JSONObject sanitizeVars(JSONObject vars, boolean full) {
        JSONObject out = new JSONObject();
        if (vars == null) {
            return out;
        }
        Iterator<String> keys = vars.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            Object value = vars.opt(key);
            try {
                if (full || value == null) {
                    out.put(key, value);
                    continue;
                }
                if (value instanceof JSONObject) {
                    out.put(key, summarizeResult((JSONObject) value, false));
                } else if (value instanceof JSONArray) {
                    String text = value.toString();
                    if (text.length() <= 2000) {
                        out.put(key, value);
                    } else {
                        JSONObject preview = new JSONObject();
                        put(preview, "truncated", true);
                        put(preview, "chars", text.length());
                        put(preview, "preview", text.substring(0, 1200));
                        out.put(key, preview);
                    }
                } else if (value instanceof String && ((String) value).length() > 2000) {
                    out.put(key, ((String) value).substring(0, 2000) + "...");
                } else {
                    out.put(key, value);
                }
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static void copyInto(JSONObject src, JSONObject dst) {
        if (src == null || dst == null) {
            return;
        }
        Iterator<String> keys = src.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            try {
                dst.put(key, src.opt(key));
            } catch (Throwable ignored) {
            }
        }
    }

    static JSONObject loadScriptDoc(String name) throws ControlException {
        return readJson(scriptFile(name));
    }

    static void put(JSONObject o, String key, Object value) {
        try {
            o.put(key, value);
        } catch (Throwable ignored) {
        }
    }
}
