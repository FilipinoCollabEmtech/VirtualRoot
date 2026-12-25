package top.niunaijun.blackbox.fake.control;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import top.niunaijun.blackbox.fake.debug.VirtualRootDebugMailbox;

/**
 * Observability backend for the control API: an NDJSON event stream (also kept in a bounded
 * in-memory ring) plus process-wide counters and host/guest metrics snapshots.
 *
 * <p>Events are written to {@code <files>/vr-debug/vr-events.log} (rotated at 2 MiB to
 * {@code vr-events.log.1}). Callers must never let observability failures affect control
 * operations.</p>
 */
public final class VirtualRootEvents {
    private static final long STARTED_AT = System.currentTimeMillis();
    private static final long MAX_FILE_BYTES = 2L * 1024L * 1024L;
    private static final int RING_CAPACITY = 500;
    private static final int MAX_MESSAGE_CHARS = 4000;

    private static final Object LOCK = new Object();
    private static final ArrayDeque<JSONObject> RING = new ArrayDeque<>();
    private static final ConcurrentHashMap<String, AtomicLong> COUNTERS = new ConcurrentHashMap<>();

    private VirtualRootEvents() {
    }

    public static File getEventsFile() {
        File dir = VirtualRootDebugMailbox.getDebugDir();
        if (dir == null) {
            return null;
        }
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            return null;
        }
        return new File(dir, "vr-events.log");
    }

    public static long startedAt() {
        return STARTED_AT;
    }

    // ---------------------------------------------------------------------------------------
    // Recording
    // ---------------------------------------------------------------------------------------

    public static void record(String type, String guest, String message) {
        record(type, guest, message, null);
    }

    public static void record(String type, String guest, String message, JSONObject extra) {
        try {
            String msg = message == null ? "" : message;
            if (msg.length() > MAX_MESSAGE_CHARS) {
                msg = msg.substring(0, MAX_MESSAGE_CHARS) + "...";
            }
            JSONObject e = new JSONObject();
            e.put("time", System.currentTimeMillis());
            e.put("type", type == null ? "" : type);
            e.put("guest", guest == null ? "" : guest);
            e.put("message", msg);
            if (extra != null) {
                Iterator<String> keys = extra.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    if (!"time".equals(key) && !"type".equals(key) && !"guest".equals(key) && !"message".equals(key)) {
                        e.put(key, extra.opt(key));
                    }
                }
            }
            synchronized (LOCK) {
                RING.addLast(e);
                while (RING.size() > RING_CAPACITY) {
                    RING.removeFirst();
                }
            }
            appendLine(e.toString());
        } catch (Throwable ignored) {
        }
    }

    private static void appendLine(String line) {
        File file = getEventsFile();
        if (file == null) {
            return;
        }
        synchronized (LOCK) {
            FileOutputStream out = null;
            try {
                if (file.exists() && file.length() > MAX_FILE_BYTES) {
                    File old = new File(file.getParentFile(), file.getName() + ".1");
                    if (old.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        old.delete();
                    }
                    //noinspection ResultOfMethodCallIgnored
                    file.renameTo(old);
                }
                out = new FileOutputStream(file, true);
                out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (Throwable ignored) {
            } finally {
                if (out != null) {
                    try {
                        out.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    public static void inc(String key) {
        add(key, 1L);
    }

    public static void add(String key, long delta) {
        if (key == null || key.isEmpty()) {
            return;
        }
        try {
            AtomicLong counter = COUNTERS.get(key);
            if (counter == null) {
                AtomicLong created = new AtomicLong(0L);
                AtomicLong prev = COUNTERS.putIfAbsent(key, created);
                counter = prev != null ? prev : created;
            }
            counter.addAndGet(delta);
        } catch (Throwable ignored) {
        }
    }

    public static long counter(String key) {
        AtomicLong counter = COUNTERS.get(key);
        return counter == null ? 0L : counter.get();
    }

    // ---------------------------------------------------------------------------------------
    // API
    // ---------------------------------------------------------------------------------------

    public static JSONObject handle(String method, JSONObject params) throws ControlException {
        if ("obs.events".equals(method)) {
            return events(params);
        }
        if ("obs.metrics".equals(method)) {
            return metrics();
        }
        if ("obs.guest".equals(method)) {
            return guestSnapshot(params);
        }
        if ("obs.events.clear".equals(method)) {
            clear();
            JSONObject o = new JSONObject();
            put(o, "cleared", true);
            return o;
        }
        throw new ControlException(ControlException.METHOD_NOT_FOUND, "unknown method: " + method);
    }

    private static JSONObject events(JSONObject params) throws ControlException {
        int limit = params == null ? 100 : params.optInt("limit", 100);
        limit = Math.max(1, Math.min(limit, 1000));
        String type = params == null ? "" : params.optString("type", "");
        String guest = params == null ? "" : params.optString("guest", "");
        long since = params == null ? 0L : params.optLong("since", 0L);

        List<JSONObject> matched = new ArrayList<>();
        File file = getEventsFile();
        boolean readFromFile = false;
        if (file != null && file.isFile()) {
            BufferedReader reader = null;
            try {
                reader = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8));
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isEmpty()) {
                        continue;
                    }
                    JSONObject e;
                    try {
                        e = new JSONObject(line);
                    } catch (Throwable ignored) {
                        continue;
                    }
                    if (!matches(e, type, guest, since)) {
                        continue;
                    }
                    matched.add(e);
                    if (matched.size() > 5000) {
                        matched.remove(0);
                    }
                }
                readFromFile = true;
            } catch (Throwable ignored) {
            } finally {
                if (reader != null) {
                    try {
                        reader.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        if (!readFromFile) {
            synchronized (LOCK) {
                for (JSONObject e : RING) {
                    if (matches(e, type, guest, since)) {
                        matched.add(e);
                    }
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
        put(o, "file", file == null ? "" : file.getAbsolutePath());
        put(o, "total", total);
        put(o, "returned", arr.length());
        put(o, "events", arr);
        return o;
    }

    private static boolean matches(JSONObject e, String type, String guest, long since) {
        if (type != null && !type.isEmpty() && !type.equals(e.optString("type", ""))) {
            return false;
        }
        if (guest != null && !guest.isEmpty() && !guest.equals(e.optString("guest", ""))) {
            return false;
        }
        return since <= 0L || e.optLong("time", 0L) >= since;
    }

    private static void clear() {
        File file = getEventsFile();
        synchronized (LOCK) {
            RING.clear();
            if (file != null && file.exists()) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
        }
    }

    private static JSONObject metrics() {
        JSONObject o = new JSONObject();
        put(o, "time", System.currentTimeMillis());
        put(o, "uptimeMs", System.currentTimeMillis() - STARTED_AT);
        put(o, "pid", android.os.Process.myPid());
        put(o, "threads", Thread.activeCount());

        JSONObject proc = readStatus(android.os.Process.myPid());
        put(o, "rssKb", proc.optLong("rssKb", -1L));
        put(o, "vmSizeKb", proc.optLong("vmSizeKb", -1L));
        put(o, "procThreads", proc.optLong("threads", -1L));

        JSONObject counters = new JSONObject();
        for (java.util.Map.Entry<String, AtomicLong> entry : COUNTERS.entrySet()) {
            put(counters, entry.getKey(), entry.getValue().get());
        }
        put(o, "counters", counters);

        int procCount = 0;
        int runningGuests = 0;
        try {
            java.util.HashSet<String> packages = new java.util.HashSet<>();
            for (JSONObject p : VirtualRootGuests.runningProcesses()) {
                procCount++;
                String pkg = p.optString("guestPackage", "");
                if (!pkg.isEmpty()) {
                    packages.add(pkg);
                }
            }
            runningGuests = packages.size();
        } catch (Throwable ignored) {
        }
        put(o, "guestProcesses", procCount);
        put(o, "guestsRunning", runningGuests);

        ControlConfig cfg = ControlServer.getConfig();
        put(o, "readOnly", cfg.readOnly);
        put(o, "allowMemoryWrite", cfg.allowMemoryWrite);
        put(o, "controlEnabled", cfg.enabled);
        put(o, "triggerEngineRunning", VirtualRootTriggers.isEngineRunning());
        put(o, "eventRingSize", ringSize());
        File file = getEventsFile();
        put(o, "eventsFile", file == null ? "" : file.getAbsolutePath());
        put(o, "eventsFileBytes", file != null && file.isFile() ? file.length() : 0L);
        return o;
    }

    private static int ringSize() {
        synchronized (LOCK) {
            return RING.size();
        }
    }

    private static JSONObject guestSnapshot(JSONObject params) {
        String pkg = params == null ? "" : params.optString("package", "").trim();
        JSONArray arr = new JSONArray();
        long now = System.currentTimeMillis();
        for (JSONObject p : VirtualRootGuests.runningProcesses()) {
            if (!pkg.isEmpty() && !pkg.equals(p.optString("guestPackage", ""))) {
                continue;
            }
            int pid = p.optInt("pid", -1);
            JSONObject entry = new JSONObject();
            try {
                Iterator<String> keys = p.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    entry.put(key, p.opt(key));
                }
            } catch (Throwable ignored) {
            }
            JSONObject status = readStatus(pid);
            put(entry, "rssKb", status.optLong("rssKb", -1L));
            put(entry, "vmSizeKb", status.optLong("vmSizeKb", -1L));
            put(entry, "threads", status.optLong("threads", -1L));
            put(entry, "state", status.optString("state", ""));
            long updated = p.optLong("updatedAt", 0L);
            put(entry, "heartbeatAgeMs", updated > 0L ? now - updated : -1L);
            arr.put(entry);
        }
        JSONObject o = new JSONObject();
        put(o, "package", pkg);
        put(o, "running", arr.length() > 0);
        put(o, "count", arr.length());
        put(o, "processes", arr);
        return o;
    }

    static JSONObject readStatus(int pid) {
        JSONObject out = new JSONObject();
        if (pid <= 0) {
            return out;
        }
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(new FileReader("/proc/" + pid + "/status"));
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("VmRSS:")) {
                    put(out, "rssKb", parseFirstLong(line));
                } else if (line.startsWith("VmSize:")) {
                    put(out, "vmSizeKb", parseFirstLong(line));
                } else if (line.startsWith("Threads:")) {
                    put(out, "threads", parseFirstLong(line));
                } else if (line.startsWith("State:")) {
                    put(out, "state", line.substring(6).trim());
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return out;
    }

    private static long parseFirstLong(String line) {
        try {
            String[] parts = line.trim().split("\\s+");
            for (int i = 1; i < parts.length; i++) {
                try {
                    return Long.parseLong(parts[i]);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return -1L;
    }

    private static void put(JSONObject o, String key, Object value) {
        try {
            o.put(key, value);
        } catch (Throwable ignored) {
        }
    }
}
