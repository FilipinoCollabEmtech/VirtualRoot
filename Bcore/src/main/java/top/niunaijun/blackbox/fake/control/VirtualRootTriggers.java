package top.niunaijun.blackbox.fake.control;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import top.niunaijun.blackbox.fake.debug.VirtualRootDebugMailbox;

/**
 * Automation triggers for the control API ({@code trigger.*}).
 *
 * <p>Trigger definitions live in {@code <files>/vr-debug/triggers/<name>.json}:
 * {@code {name, enabled, guest, userId?, process?, cooldownMs?, oneShot?, maxRuns?,
 * when: {...}, action: {script: "..."} | {steps: [...]}, vars?}}. A background engine thread
 * started with the control server evaluates conditions and runs the action script through
 * {@link VirtualRootScripts}; each {@code call} inside the action is still subject to the
 * read-only / memory-write gates.</p>
 *
 * <p>Condition types ({@code when.type}):</p>
 * <ul>
 *   <li>{@code interval} - every {@code everyMs} while the control server runs.</li>
 *   <li>{@code procStart} / {@code procStop} - a matching guest process appears / disappears.</li>
 *   <li>{@code pathExists} - a guest filesystem path transitions from missing to existing.</li>
 *   <li>{@code fileChange} - a guest filesystem path's existence/size/mtime changes.</li>
 *   <li>{@code memValue} - a guest memory value changes (no {@code value}) or matches
 *       {@code value} + {@code cmp} on a false-to-true edge.</li>
 *   <li>{@code hookHit} - a process's native hook hit counter increases.</li>
 * </ul>
 */
public final class VirtualRootTriggers {
    private static final long TICK_MS = 500L;
    private static final int RUNS_CAPACITY = 100;
    private static final String[] CONDITION_TYPES = {
            "interval", "procStart", "procStop", "pathExists", "fileChange", "memValue", "hookHit"
    };

    private static final Object LOCK = new Object();
    private static final Map<String, State> STATES = new LinkedHashMap<>();
    private static final Object RUNS_LOCK = new Object();
    private static final ArrayDeque<JSONObject> RUNS = new ArrayDeque<>();

    private static volatile boolean sEngineRunning = false;
    private static Thread sEngineThread;

    private VirtualRootTriggers() {
    }

    private static final class State {
        String name;
        JSONObject def;
        long nextIntervalAt;
        Set<Integer> knownPids = new HashSet<>();
        boolean baselineInitialized;
        boolean pathWasExisting;
        String lastFileFp;
        boolean fileBaselineSet;
        String lastHookHits;
        String lastMemRaw;
        boolean memHasRaw;
        boolean memConditionWas;
        boolean memCondInit;
        long lastFiredAt;
        long runs;
        long lastRunAt;
        boolean lastOk;
        String lastError = "";
        JSONObject lastResult;
    }

    // ---------------------------------------------------------------------------------------
    // Engine lifecycle
    // ---------------------------------------------------------------------------------------

    public static boolean isEngineRunning() {
        return sEngineRunning;
    }

    public static void startEngine() {
        if (!ControlServer.isMainProcess()) {
            return;
        }
        synchronized (LOCK) {
            if (sEngineRunning) {
                return;
            }
            loadAllLocked();
            sEngineRunning = true;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    engineLoop();
                }
            }, "vr-trigger-engine");
            t.setDaemon(true);
            sEngineThread = t;
            t.start();
        }
    }

    public static void stopEngine() {
        synchronized (LOCK) {
            sEngineRunning = false;
            if (sEngineThread != null) {
                sEngineThread.interrupt();
            }
            sEngineThread = null;
        }
    }

    private static void engineLoop() {
        while (sEngineRunning) {
            try {
                tick();
            } catch (Throwable t) {
                VirtualRootEvents.record("trigger.error", "", "engine tick failed: " + t);
            }
            try {
                Thread.sleep(TICK_MS);
            } catch (InterruptedException e) {
                if (!sEngineRunning) {
                    break;
                }
            }
        }
    }

    private static void loadAllLocked() {
        STATES.clear();
        File dir = getTriggersDir();
        if (dir == null || !dir.isDirectory()) {
            return;
        }
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File f : files) {
            if (f == null || !f.isFile() || !f.getName().endsWith(".json")) {
                continue;
            }
            try {
                JSONObject def = new JSONObject(VirtualRootDebugMailbox.readText(f));
                String name = VirtualRootScripts.validateName(def.optString("name", f.getName().substring(0, f.getName().length() - 5)));
                put(def, "name", name);
                STATES.put(name, newState(name, def));
            } catch (Throwable ignored) {
            }
        }
    }

    private static State newState(String name, JSONObject def) {
        State s = new State();
        s.name = name;
        s.def = def;
        JSONObject when = def.optJSONObject("when");
        long every = when == null ? 0L : when.optLong("everyMs", 0L);
        s.nextIntervalAt = every > 0L ? System.currentTimeMillis() + every : 0L;
        return s;
    }

    // ---------------------------------------------------------------------------------------
    // Storage
    // ---------------------------------------------------------------------------------------

    private static File getTriggersDir() {
        File dir = VirtualRootDebugMailbox.getDebugDir();
        if (dir == null) {
            return null;
        }
        return new File(dir, "triggers");
    }

    private static File triggerFile(String name) throws ControlException {
        File dir = VirtualRootScripts.ensureDir(getTriggersDir());
        return new File(dir, VirtualRootScripts.validateName(name) + ".json");
    }

    // ---------------------------------------------------------------------------------------
    // API
    // ---------------------------------------------------------------------------------------

    public static JSONObject handle(String method, JSONObject params) throws ControlException {
        if ("trigger.list".equals(method)) {
            return list();
        }
        if ("trigger.get".equals(method)) {
            return get(params);
        }
        if ("trigger.save".equals(method)) {
            return save(params);
        }
        if ("trigger.delete".equals(method)) {
            return delete(params);
        }
        if ("trigger.enable".equals(method)) {
            return enable(params);
        }
        if ("trigger.reset".equals(method)) {
            return reset(params);
        }
        if ("trigger.runs".equals(method)) {
            return runs(params);
        }
        throw new ControlException(ControlException.METHOD_NOT_FOUND, "unknown method: " + method);
    }

    private static JSONObject list() {
        List<JSONObject> items = new ArrayList<>();
        synchronized (LOCK) {
            for (State s : STATES.values()) {
                items.add(briefJson(s));
            }
        }
        Collections.sort(items, new Comparator<JSONObject>() {
            @Override
            public int compare(JSONObject a, JSONObject b) {
                return a.optString("name", "").compareToIgnoreCase(b.optString("name", ""));
            }
        });
        JSONArray arr = new JSONArray();
        for (JSONObject item : items) {
            arr.put(item);
        }
        JSONObject o = new JSONObject();
        put(o, "engineRunning", sEngineRunning);
        put(o, "triggers", arr);
        put(o, "count", arr.length());
        return o;
    }

    private static JSONObject briefJson(State s) {
        JSONObject o = new JSONObject();
        put(o, "name", s.name);
        put(o, "enabled", s.def.optBoolean("enabled", true));
        put(o, "guest", guestOf(s.def));
        put(o, "process", processOf(s.def));
        JSONObject when = s.def.optJSONObject("when");
        put(o, "whenType", when == null ? "" : when.optString("type", ""));
        put(o, "runs", s.runs);
        put(o, "lastFiredAt", s.lastFiredAt);
        put(o, "lastRunAt", s.lastRunAt);
        put(o, "lastOk", s.lastOk);
        put(o, "lastError", s.lastError);
        return o;
    }

    private static JSONObject get(JSONObject params) throws ControlException {
        String name = VirtualRootScripts.validateName(params == null ? "" : params.optString("name", ""));
        synchronized (LOCK) {
            State s = STATES.get(name);
            if (s == null) {
                File f = triggerFile(name);
                if (!f.isFile()) {
                    throw ControlException.notFound("trigger not found: " + name);
                }
                try {
                    JSONObject def = new JSONObject(VirtualRootDebugMailbox.readText(f));
                    s = newState(name, def);
                    STATES.put(name, s);
                } catch (Throwable t) {
                    throw new ControlException(ControlException.INTERNAL_ERROR, "invalid trigger file: " + t.getMessage());
                }
            }
            JSONObject o = briefJson(s);
            put(o, "def", s.def);
            put(o, "lastResult", s.lastResult);
            return o;
        }
    }

    private static JSONObject save(JSONObject params) throws ControlException {
        if (params == null) {
            throw ControlException.invalid("params required");
        }
        String name = VirtualRootScripts.validateName(params.optString("name", ""));
        JSONObject def = sanitizeDef(name, params);
        File file = triggerFile(name);
        if (file.exists() && !params.optBoolean("overwrite", true)) {
            throw ControlException.invalid("trigger already exists: " + name + " (pass overwrite=true)");
        }
        if (!VirtualRootDebugMailbox.writeAtomic(file, def.toString().getBytes(StandardCharsets.UTF_8))) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "failed to write trigger: " + name);
        }
        synchronized (LOCK) {
            STATES.put(name, newState(name, def));
        }
        VirtualRootEvents.record("trigger.save", guestOf(def), "saved trigger " + name
                + " when=" + def.optJSONObject("when").optString("type", ""));
        return def;
    }

    private static JSONObject sanitizeDef(String name, JSONObject params) throws ControlException {
        JSONObject when = params.optJSONObject("when");
        if (when == null) {
            throw ControlException.invalid("when object is required");
        }
        String type = when.optString("type", "").trim();
        if (!isConditionType(type)) {
            throw ControlException.invalid("unsupported when.type: " + type + " (use interval, procStart, procStop, pathExists, fileChange, memValue or hookHit)");
        }
        if ("interval".equals(type) && when.optLong("everyMs", 0L) < 100L) {
            throw ControlException.invalid("interval trigger requires everyMs >= 100");
        }
        if ("pathExists".equals(type) || "fileChange".equals(type)) {
            if (when.optJSONObject("target") == null && when.optString("path", "").trim().isEmpty()) {
                throw ControlException.invalid(type + " trigger requires when.path or when.target");
            }
        }
        if ("memValue".equals(type)) {
            if (when.optString("address", "").trim().isEmpty()) {
                throw ControlException.invalid("memValue trigger requires when.address");
            }
        }
        JSONObject action = params.optJSONObject("action");
        if (action == null || (!action.has("script") && !action.has("steps"))) {
            throw ControlException.invalid("action with script or steps is required");
        }
        JSONObject def = new JSONObject();
        put(def, "name", name);
        put(def, "enabled", params.optBoolean("enabled", true));
        put(def, "guest", params.optString("guest", params.optString("package", "")));
        put(def, "userId", params.optInt("userId", 0));
        put(def, "process", params.optString("process", ""));
        put(def, "scope", params.optString("scope", "data"));
        put(def, "cooldownMs", Math.max(0L, params.optLong("cooldownMs", 0L)));
        put(def, "oneShot", params.optBoolean("oneShot", false));
        put(def, "maxRuns", Math.max(0, params.optInt("maxRuns", 0)));
        put(def, "when", when);
        put(def, "action", action);
        if (params.has("vars")) {
            put(def, "vars", params.optJSONObject("vars"));
        }
        put(def, "updatedAt", System.currentTimeMillis());
        return def;
    }

    private static boolean isConditionType(String type) {
        for (String t : CONDITION_TYPES) {
            if (t.equals(type)) {
                return true;
            }
        }
        return false;
    }

    private static JSONObject delete(JSONObject params) throws ControlException {
        String name = VirtualRootScripts.validateName(params == null ? "" : params.optString("name", ""));
        File file = triggerFile(name);
        boolean existed;
        synchronized (LOCK) {
            existed = STATES.remove(name) != null;
        }
        if (file.exists()) {
            existed = true;
            if (!file.delete()) {
                throw new ControlException(ControlException.INTERNAL_ERROR, "failed to delete trigger: " + name);
            }
        }
        if (!existed) {
            throw ControlException.notFound("trigger not found: " + name);
        }
        JSONObject o = new JSONObject();
        put(o, "name", name);
        put(o, "deleted", true);
        VirtualRootEvents.record("trigger.delete", "", "deleted trigger " + name);
        return o;
    }

    private static JSONObject enable(JSONObject params) throws ControlException {
        String name = VirtualRootScripts.validateName(params == null ? "" : params.optString("name", ""));
        boolean enabled = params != null && params.optBoolean("enabled", true);
        synchronized (LOCK) {
            State s = STATES.get(name);
            if (s == null) {
                File f = triggerFile(name);
                if (!f.isFile()) {
                    throw ControlException.notFound("trigger not found: " + name);
                }
                try {
                    JSONObject def = new JSONObject(VirtualRootDebugMailbox.readText(f));
                    s = newState(name, def);
                    STATES.put(name, s);
                } catch (Throwable t) {
                    throw new ControlException(ControlException.INTERNAL_ERROR, "invalid trigger file: " + t.getMessage());
                }
            }
            put(s.def, "enabled", enabled);
            put(s.def, "updatedAt", System.currentTimeMillis());
            File file = triggerFile(name);
            if (!VirtualRootDebugMailbox.writeAtomic(file, s.def.toString().getBytes(StandardCharsets.UTF_8))) {
                throw new ControlException(ControlException.INTERNAL_ERROR, "failed to write trigger: " + name);
            }
            resetRuntime(s);
            JSONObject o = briefJson(s);
            put(o, "def", s.def);
            return o;
        }
    }

    private static JSONObject reset(JSONObject params) throws ControlException {
        String name = VirtualRootScripts.validateName(params == null ? "" : params.optString("name", ""));
        synchronized (LOCK) {
            State s = STATES.get(name);
            if (s == null) {
                throw ControlException.notFound("trigger not found: " + name);
            }
            resetRuntime(s);
            return briefJson(s);
        }
    }

    private static void resetRuntime(State s) {
        JSONObject def = s.def;
        State fresh = newState(s.name, def);
        s.nextIntervalAt = fresh.nextIntervalAt;
        s.knownPids = fresh.knownPids;
        s.baselineInitialized = false;
        s.pathWasExisting = false;
        s.lastFileFp = null;
        s.fileBaselineSet = false;
        s.lastHookHits = null;
        s.lastMemRaw = null;
        s.memHasRaw = false;
        s.memConditionWas = false;
        s.memCondInit = false;
        s.lastFiredAt = 0L;
        s.runs = 0L;
        s.lastRunAt = 0L;
        s.lastOk = false;
        s.lastError = "";
        s.lastResult = null;
    }

    private static JSONObject runs(JSONObject params) {
        String filter = params == null ? "" : params.optString("name", "").trim();
        int limit = params == null ? 20 : params.optInt("limit", 20);
        limit = Math.max(1, Math.min(limit, RUNS_CAPACITY));
        List<JSONObject> matched = new ArrayList<>();
        synchronized (RUNS_LOCK) {
            for (JSONObject r : RUNS) {
                if (filter.isEmpty() || filter.equals(r.optString("trigger", ""))) {
                    matched.add(r);
                }
            }
        }
        int total = matched.size();
        int from = Math.max(0, total - limit);
        JSONArray arr = new JSONArray();
        for (int i = from; i < total; i++) {
            arr.put(matched.get(i));
        }
        JSONObject o = new JSONObject();
        put(o, "total", total);
        put(o, "returned", arr.length());
        put(o, "runs", arr);
        return o;
    }

    // ---------------------------------------------------------------------------------------
    // Engine tick
    // ---------------------------------------------------------------------------------------

    private static void tick() {
        synchronized (LOCK) {
            if (STATES.isEmpty()) {
                return;
            }
            long now = System.currentTimeMillis();
            List<State> snapshot = new ArrayList<>(STATES.values());
            for (State state : snapshot) {
                try {
                    if (!state.def.optBoolean("enabled", true)) {
                        continue;
                    }
                    JSONObject when = state.def.optJSONObject("when");
                    if (when == null) {
                        continue;
                    }
                    JSONObject event = evaluate(state, when, now);
                    if (event != null) {
                        maybeFire(state, event, now);
                    }
                } catch (Throwable t) {
                    // never let one trigger break the engine
                }
            }
        }
    }

    private static JSONObject evaluate(State state, JSONObject when, long now) {
        String type = when.optString("type", "");
        if ("interval".equals(type)) {
            long every = Math.max(100L, when.optLong("everyMs", 1000L));
            if (state.nextIntervalAt <= 0L) {
                state.nextIntervalAt = now + every;
                return null;
            }
            if (now < state.nextIntervalAt) {
                return null;
            }
            state.nextIntervalAt += every;
            if (state.nextIntervalAt <= now) {
                state.nextIntervalAt = now + every;
            }
            JSONObject event = new JSONObject();
            put(event, "type", type);
            put(event, "intervalMs", every);
            put(event, "time", now);
            return event;
        }
        if ("procStart".equals(type) || "procStop".equals(type)) {
            Set<Integer> current = new HashSet<>();
            List<JSONObject> procs = matchingProcesses(state.def);
            for (JSONObject p : procs) {
                int pid = p.optInt("pid", -1);
                if (pid > 0) {
                    current.add(pid);
                }
            }
            if (!state.baselineInitialized) {
                state.knownPids = current;
                state.baselineInitialized = true;
                return null;
            }
            Set<Integer> changed = new HashSet<>();
            if ("procStart".equals(type)) {
                for (Integer pid : current) {
                    if (!state.knownPids.contains(pid)) {
                        changed.add(pid);
                    }
                }
            } else {
                for (Integer pid : state.knownPids) {
                    if (!current.contains(pid)) {
                        changed.add(pid);
                    }
                }
            }
            state.knownPids = current;
            if (changed.isEmpty()) {
                return null;
            }
            JSONObject event = new JSONObject();
            put(event, "type", type);
            put(event, "pids", new JSONArray(new ArrayList<Object>(new java.util.TreeSet<>(changed))));
            put(event, "time", now);
            return event;
        }
        if ("pathExists".equals(type) || "fileChange".equals(type)) {
            VirtualRootFs.Resolved resolved;
            try {
                resolved = VirtualRootFs.resolve(fsParams(state.def, when));
            } catch (ControlException e) {
                return null;
            }
            File file = resolved.real;
            boolean exists = file.exists();
            if ("pathExists".equals(type)) {
                if (!state.baselineInitialized) {
                    state.pathWasExisting = exists;
                    state.baselineInitialized = true;
                    return null;
                }
                boolean appeared = exists && !state.pathWasExisting;
                state.pathWasExisting = exists;
                if (!appeared) {
                    return null;
                }
                JSONObject event = new JSONObject();
                put(event, "type", type);
                put(event, "path", resolved.virtualPath);
                put(event, "realPath", file.getAbsolutePath());
                put(event, "time", now);
                return event;
            }
            String fp = !exists ? "missing"
                    : (file.isDirectory() ? "dir:" : "file:") + file.length() + ":" + file.lastModified();
            if (!state.fileBaselineSet) {
                state.lastFileFp = fp;
                state.fileBaselineSet = true;
                return null;
            }
            if (fp.equals(state.lastFileFp)) {
                return null;
            }
            String previous = state.lastFileFp;
            state.lastFileFp = fp;
            JSONObject event = new JSONObject();
            put(event, "type", type);
            put(event, "path", resolved.virtualPath);
            put(event, "realPath", file.getAbsolutePath());
            put(event, "from", previous);
            put(event, "to", fp);
            put(event, "time", now);
            return event;
        }
        if ("memValue".equals(type)) {
            return evaluateMem(state, when, now);
        }
        if ("hookHit".equals(type)) {
            return evaluateHook(state, when, now);
        }
        return null;
    }

    private static JSONObject evaluateMem(State state, JSONObject when, long now) {
        int pid = targetPidFor(state.def, when);
        if (pid <= 0) {
            state.memCondInit = false;
            state.memHasRaw = false;
            return null;
        }
        long address = parseLong(when.optString("address", ""), -1L);
        if (address < 0L) {
            return null;
        }
        String type = when.optString("type", "dword").toLowerCase();
        int length = byteLength(type, when.optInt("length", 0));
        JSONObject params = new JSONObject();
        put(params, "action", "mem_read");
        put(params, "addr", address);
        put(params, "length", length);
        put(params, "live", true);
        JSONObject resp = VirtualRootDebugMailbox.call(pid, "mem_read", params, 2500L);
        if (resp == null || !resp.optString("error", "").isEmpty()) {
            state.memCondInit = false;
            state.memHasRaw = false;
            return null;
        }
        String dataHex = resp.optString("data", "").toLowerCase();
        if (dataHex.length() < length * 2) {
            return null;
        }
        Object current = decodeMemValue(type, dataHex);
        if (current == null) {
            return null;
        }
        if (when.has("value") && !when.isNull("value")) {
            if (!state.memCondInit) {
                state.memConditionWas = false;
                state.memCondInit = true;
            }
            String expected = stringify(when.opt("value"));
            String cmp = when.optString("cmp", when.optString("compare", "eq"));
            boolean cond = compareMemValue(current, expected, cmp);
            boolean previous = state.memConditionWas;
            state.memConditionWas = cond;
            boolean retrigger = when.optBoolean("retrigger", false);
            if (cond && (!previous || retrigger)) {
                JSONObject event = new JSONObject();
                put(event, "type", "memValue");
                put(event, "pid", pid);
                put(event, "address", "0x" + Long.toHexString(address));
                put(event, "memType", type);
                put(event, "value", String.valueOf(current));
                put(event, "raw", dataHex.substring(0, length * 2));
                put(event, "time", now);
                return event;
            }
            return null;
        }
        if (!state.memHasRaw) {
            state.lastMemRaw = dataHex;
            state.memHasRaw = true;
            return null;
        }
        if (dataHex.equals(state.lastMemRaw)) {
            return null;
        }
        String previousRaw = state.lastMemRaw;
        state.lastMemRaw = dataHex;
        JSONObject event = new JSONObject();
        put(event, "type", "memValue");
        put(event, "pid", pid);
        put(event, "address", "0x" + Long.toHexString(address));
        put(event, "memType", type);
        put(event, "value", String.valueOf(current));
        put(event, "from", previousRaw);
        put(event, "to", dataHex);
        put(event, "time", now);
        return event;
    }

    private static JSONObject evaluateHook(State state, JSONObject when, long now) {
        int pid = targetPidFor(state.def, when);
        if (pid <= 0) {
            state.lastHookHits = null;
            return null;
        }
        JSONObject params = new JSONObject();
        put(params, "action", "hook_poll");
        if (when.has("handle")) {
            put(params, "handle", when.optInt("handle", -1));
        }
        JSONObject resp = VirtualRootDebugMailbox.call(pid, "hook_poll", params, 2500L);
        if (resp == null || !resp.optString("error", "").isEmpty()) {
            state.lastHookHits = null;
            return null;
        }
        long total = resp.optLong("totalHits", 0L);
        if (state.lastHookHits == null) {
            state.lastHookHits = String.valueOf(total);
            return null;
        }
        long previous = parseLong(state.lastHookHits, 0L);
        state.lastHookHits = String.valueOf(total);
        if (total <= previous) {
            return null;
        }
        JSONObject event = new JSONObject();
        put(event, "type", "hookHit");
        put(event, "pid", pid);
        put(event, "hits", total);
        put(event, "delta", total - previous);
        put(event, "time", now);
        if (when.has("handle")) {
            put(event, "handle", when.optInt("handle", -1));
        }
        return event;
    }

    private static void maybeFire(final State state, JSONObject event, long now) {
        long cooldown = Math.max(0L, state.def.optLong("cooldownMs", 0L));
        if (cooldown > 0L && state.lastFiredAt > 0L && now - state.lastFiredAt < cooldown) {
            return;
        }
        if (state.def.optBoolean("oneShot", false) && state.runs > 0L) {
            return;
        }
        int maxRuns = state.def.optInt("maxRuns", 0);
        if (maxRuns > 0 && state.runs >= maxRuns) {
            return;
        }
        state.lastFiredAt = now;
        state.runs++;
        final String name = state.name;
        final String guest = guestOf(state.def);
        final JSONObject action = state.def.optJSONObject("action");
        if (action == null) {
            return;
        }
        final JSONObject vars = new JSONObject();
        try {
            JSONObject defVars = state.def.optJSONObject("vars");
            if (defVars != null) {
                Iterator<String> it = defVars.keys();
                while (it.hasNext()) {
                    String key = it.next();
                    vars.put(key, defVars.opt(key));
                }
            }
            vars.put("trigger", name);
            vars.put("guest", guest);
            vars.put("package", guest);
            vars.put("process", processOf(state.def));
            vars.put("event", event);
        } catch (Throwable ignored) {
        }
        try {
            final JSONObject actionCopy = new JSONObject(action.toString());
            Thread worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    long t0 = System.currentTimeMillis();
                    JSONObject result = VirtualRootScripts.runAction(actionCopy, vars, 0L);
                    boolean ok = result.optBoolean("ok", false);
                    String error = result.optString("error", "");
                    long elapsed = result.optLong("elapsedMs", System.currentTimeMillis() - t0);
                    JSONObject run = new JSONObject();
                    put(run, "time", t0);
                    put(run, "trigger", name);
                    put(run, "guest", guest);
                    put(run, "ok", ok);
                    put(run, "error", error);
                    put(run, "elapsedMs", elapsed);
                    put(run, "runId", result.optString("runId", ""));
                    put(run, "steps", result.optInt("stepsExecuted", 0));
                    synchronized (RUNS_LOCK) {
                        RUNS.addLast(run);
                        while (RUNS.size() > RUNS_CAPACITY) {
                            RUNS.removeFirst();
                        }
                    }
                    synchronized (LOCK) {
                        State live = STATES.get(name);
                        if (live != null) {
                            live.lastRunAt = t0;
                            live.lastOk = ok;
                            live.lastError = error;
                            JSONObject summary = new JSONObject();
                            put(summary, "runId", run.optString("runId", ""));
                            put(summary, "ok", ok);
                            put(summary, "error", error);
                            put(summary, "elapsedMs", elapsed);
                            put(summary, "steps", run.optInt("steps", 0));
                            live.lastResult = summary;
                        }
                    }
                    VirtualRootEvents.inc("triggers.fired");
                    if (!ok) {
                        VirtualRootEvents.inc("triggers.errors");
                    }
                    JSONObject extra = new JSONObject();
                    put(extra, "trigger", name);
                    put(extra, "ok", ok);
                    put(extra, "elapsedMs", elapsed);
                    put(extra, "runId", run.optString("runId", ""));
                    VirtualRootEvents.record("trigger.fired", guest, "fired " + name + " ok=" + ok
                            + (ok ? "" : " error=" + error), extra);
                }
            }, "vr-trigger-" + name);
            worker.setDaemon(true);
            worker.start();
        } catch (Throwable t) {
            VirtualRootEvents.record("trigger.error", guest, "cannot start action for " + name + ": " + t);
        }
    }

    // ---------------------------------------------------------------------------------------
    // Condition helpers
    // ---------------------------------------------------------------------------------------

    private static String guestOf(JSONObject def) {
        return def.optString("guest", "").trim();
    }

    private static String processOf(JSONObject def) {
        return def.optString("process", "").trim();
    }

    private static List<JSONObject> matchingProcesses(JSONObject def) {
        String pkg = guestOf(def);
        String proc = processOf(def);
        List<JSONObject> out = new ArrayList<>();
        for (JSONObject p : VirtualRootGuests.runningProcesses()) {
            if (!pkg.isEmpty() && !pkg.equals(p.optString("guestPackage", ""))) {
                continue;
            }
            String gp = p.optString("guestProcess", "");
            if (!proc.isEmpty() && !gp.equals(proc) && !gp.endsWith(":" + proc)) {
                continue;
            }
            out.add(p);
        }
        return out;
    }

    private static int targetPidFor(JSONObject def, JSONObject when) {
        if (when != null && when.optInt("pid", -1) > 0) {
            return when.optInt("pid", -1);
        }
        JSONObject params = new JSONObject();
        put(params, "package", guestOf(def));
        String proc = processOf(def);
        if (proc.isEmpty() && when != null) {
            proc = when.optString("process", "");
        }
        put(params, "process", proc);
        try {
            return ControlApi.targetPid(params);
        } catch (Throwable t) {
            return -1;
        }
    }

    private static JSONObject fsParams(JSONObject def, JSONObject when) {
        JSONObject p = new JSONObject();
        JSONObject target = when.optJSONObject("target");
        if (target != null) {
            Iterator<String> keys = target.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                put(p, key, target.opt(key));
            }
        }
        if (!p.has("package")) {
            put(p, "package", guestOf(def));
        }
        if (!p.has("userId")) {
            put(p, "userId", def.optInt("userId", when.optInt("userId", 0)));
        }
        if (!p.has("scope")) {
            put(p, "scope", when.optString("scope", def.optString("scope", "data")));
        }
        if (!p.has("path")) {
            put(p, "path", when.optString("path", ""));
        }
        return p;
    }

    private static int byteLength(String type, int explicit) {
        if (explicit > 0) {
            return Math.max(1, Math.min(explicit, 64));
        }
        if ("byte".equals(type)) {
            return 1;
        }
        if ("word".equals(type)) {
            return 2;
        }
        if ("qword".equals(type) || "double".equals(type)) {
            return 8;
        }
        if ("float".equals(type) || "dword".equals(type)) {
            return 4;
        }
        return 4;
    }

    private static Object decodeMemValue(String type, String dataHex) {
        try {
            int len = byteLength(type, 0);
            if (dataHex.length() < len * 2) {
                return null;
            }
            if ("float".equals(type)) {
                int bits = 0;
                for (int i = 0; i < 4; i++) {
                    bits |= (Integer.parseInt(dataHex.substring(i * 2, i * 2 + 2), 16) & 0xFF) << (8 * i);
                }
                return Float.intBitsToFloat(bits);
            }
            if ("double".equals(type)) {
                long bits = 0L;
                for (int i = 0; i < 8; i++) {
                    bits |= ((long) Integer.parseInt(dataHex.substring(i * 2, i * 2 + 2), 16) & 0xFFL) << (8 * i);
                }
                return Double.longBitsToDouble(bits);
            }
            int size = "byte".equals(type) ? 1 : ("word".equals(type) ? 2 : ("qword".equals(type) ? 8 : 4));
            byte[] bytes = new byte[size];
            for (int i = 0; i < size; i++) {
                bytes[size - 1 - i] = (byte) Integer.parseInt(dataHex.substring(i * 2, i * 2 + 2), 16);
            }
            return new BigInteger(bytes);
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean compareMemValue(Object current, String expected, String cmp) {
        BigDecimal cur = toBigDecimal(current);
        BigDecimal exp = parseBigDecimal(expected);
        if (cur == null || exp == null) {
            return false;
        }
        int c = cur.compareTo(exp);
        String op = cmp == null ? "eq" : cmp.trim().toLowerCase();
        if ("==".equals(op) || "eq".equals(op)) {
            return c == 0;
        }
        if ("!=".equals(op) || "ne".equals(op)) {
            return c != 0;
        }
        if ("gt".equals(op) || ">".equals(op)) {
            return c > 0;
        }
        if ("lt".equals(op) || "<".equals(op)) {
            return c < 0;
        }
        if ("ge".equals(op) || ">=".equals(op)) {
            return c >= 0;
        }
        if ("le".equals(op) || "<=".equals(op)) {
            return c <= 0;
        }
        return false;
    }

    private static BigDecimal toBigDecimal(Object value) {
        try {
            if (value instanceof BigInteger) {
                return new BigDecimal((BigInteger) value);
            }
            if (value instanceof BigDecimal) {
                return (BigDecimal) value;
            }
            if (value instanceof Number) {
                return BigDecimal.valueOf(((Number) value).doubleValue());
            }
            return parseBigDecimal(String.valueOf(value));
        } catch (Throwable t) {
            return null;
        }
    }

    private static BigDecimal parseBigDecimal(String text) {
        if (text == null) {
            return null;
        }
        String t = text.trim();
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
