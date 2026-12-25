package top.niunaijun.blackbox.fake.debug;

import android.os.Process;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import top.niunaijun.blackbox.core.NativeCore;

/**
 * Guest-side native instrumentation hooks. Runs inside each guest process and answers the
 * {@code hook_*} mailbox actions issued by the host control API ({@code hooks.*}).
 *
 * <p>Hooks use Dobby entry instrumentation on a resolved native symbol (for example
 * {@code open} in {@code libc.so} or an exported function in a game's native library). Each
 * hook counts invocations and records the first four argument registers of the most recent
 * call; it never modifies arguments or return values.</p>
 *
 * <p>Installed hooks only live as long as the process; the registry is recreated when the
 * agent starts in a new process.</p>
 */
public final class VirtualRootHooks {
    private static final String TAG = "VRHooks";
    private static final int MAX_HOOKS = 32;

    private static final Object LOCK = new Object();
    private static final LinkedHashMap<Integer, Entry> sEntries = new LinkedHashMap<>();

    private static final class Entry {
        int handle;
        String name;
        String symbol;
        String library;
        long address;
        long installedAt;
    }

    private VirtualRootHooks() {
    }

    public static JSONObject handle(String action, JSONObject params) {
        JSONObject out;
        try {
            if ("hook_install".equals(action)) {
                out = install(params);
            } else if ("hook_uninstall".equals(action)) {
                out = uninstall(params);
            } else if ("hook_list".equals(action)) {
                out = list(params);
            } else if ("hook_poll".equals(action)) {
                out = poll(params);
            } else if ("hook_clear".equals(action)) {
                out = clear();
            } else {
                out = new JSONObject();
                put(out, "error", "unknown hook action: " + action);
            }
        } catch (Throwable t) {
            out = new JSONObject();
            put(out, "error", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
        put(out, "action", action);
        put(out, "pid", Process.myPid());
        return out;
    }

    private static JSONObject install(JSONObject params) throws Exception {
        String symbol = str(params, "symbol", "").trim();
        String library = str(params, "library", "").trim();
        if (library.isEmpty()) {
            library = "libc.so";
        }
        String name = str(params, "name", "").trim();
        if (name.isEmpty()) {
            name = symbol.isEmpty() ? "hook" : symbol;
        }
        long address = parseAddress(params.opt("address"));
        if (address <= 0 && symbol.isEmpty()) {
            throw new IllegalArgumentException("symbol (or raw address) is required");
        }
        int handle;
        synchronized (LOCK) {
            handle = NativeCore.hookNative(address, address > 0 ? null : symbol, library);
            if (handle == 0) {
                throw new IllegalStateException("symbol not found: " + symbol + " in " + library);
            }
            if (handle == -1) {
                throw new IllegalStateException("hook table is full (" + MAX_HOOKS + " hooks per process)");
            }
            if (handle == -2) {
                throw new IllegalStateException("DobbyInstrument failed for " + (address > 0
                        ? "0x" + Long.toHexString(address) : symbol + " in " + library));
            }
            Entry existing = sEntries.get(handle);
            boolean reused = existing != null;
            if (!reused) {
                Entry e = new Entry();
                e.handle = handle;
                e.name = name;
                e.symbol = symbol;
                e.library = library;
                e.address = address;
                e.installedAt = System.currentTimeMillis();
                sEntries.put(handle, e);
            }
            JSONObject out = new JSONObject();
            Entry entry = sEntries.get(handle);
            put(out, "installed", true);
            put(out, "reused", reused);
            put(out, "handle", handle);
            put(out, "name", entry.name);
            put(out, "symbol", entry.symbol);
            put(out, "library", entry.library);
            put(out, "address", addressHex(entry, null));
            return out;
        }
    }

    private static JSONObject uninstall(JSONObject params) throws Exception {
        int handle = params == null ? -1 : params.optInt("handle", -1);
        if (handle <= 0) {
            throw new IllegalArgumentException("handle is required");
        }
        synchronized (LOCK) {
            Entry entry = sEntries.get(handle);
            if (entry == null) {
                throw new IllegalArgumentException("no hook with handle " + handle);
            }
            boolean ok = NativeCore.hookNativeUninstall(handle);
            sEntries.remove(handle);
            JSONObject out = new JSONObject();
            put(out, "uninstalled", ok);
            put(out, "handle", handle);
            put(out, "name", entry.name);
            put(out, "symbol", entry.symbol);
            return out;
        }
    }

    private static JSONObject list(JSONObject params) {
        synchronized (LOCK) {
            JSONObject out = new JSONObject();
            JSONArray hooks = new JSONArray();
            long totalHits = 0L;
            for (Entry entry : sEntries.values()) {
                JSONObject h = entryJson(entry);
                totalHits += h.optLong("hits", 0L);
                hooks.put(h);
            }
            put(out, "hooks", hooks);
            put(out, "count", hooks.length());
            put(out, "maxHooks", MAX_HOOKS);
            put(out, "totalHits", totalHits);
            return out;
        }
    }

    private static JSONObject poll(JSONObject params) {
        int only = params == null ? -1 : params.optInt("handle", -1);
        synchronized (LOCK) {
            JSONObject out = new JSONObject();
            JSONArray hooks = new JSONArray();
            long totalHits = 0L;
            for (Entry entry : sEntries.values()) {
                if (only > 0 && entry.handle != only) {
                    continue;
                }
                JSONObject h = entryJson(entry);
                totalHits += h.optLong("hits", 0L);
                hooks.put(h);
            }
            if (only > 0 && hooks.length() == 0) {
                put(out, "error", "no hook with handle " + only);
            }
            put(out, "hooks", hooks);
            put(out, "count", hooks.length());
            put(out, "totalHits", totalHits);
            return out;
        }
    }

    private static JSONObject clear() {
        synchronized (LOCK) {
            List<Integer> handles = new ArrayList<>(sEntries.keySet());
            int removed = 0;
            for (Integer handle : handles) {
                try {
                    if (NativeCore.hookNativeUninstall(handle)) {
                        removed++;
                    }
                } catch (Throwable ignored) {
                }
                sEntries.remove(handle);
            }
            JSONObject out = new JSONObject();
            put(out, "cleared", removed);
            return out;
        }
    }

    private static JSONObject entryJson(Entry entry) {
        JSONObject h = new JSONObject();
        long[] stats = null;
        try {
            stats = NativeCore.hookNativeStats(entry.handle);
        } catch (Throwable ignored) {
        }
        put(h, "handle", entry.handle);
        put(h, "name", entry.name);
        put(h, "symbol", entry.symbol);
        put(h, "library", entry.library);
        put(h, "installedAt", entry.installedAt);
        if (stats != null && stats.length >= 7) {
            put(h, "hits", stats[0]);
            JSONArray args = new JSONArray();
            for (int i = 1; i <= 4; i++) {
                args.put("0x" + Long.toHexString(stats[i]));
            }
            put(h, "lastArgs", args);
            JSONArray dec = new JSONArray();
            for (int i = 1; i <= 4; i++) {
                dec.put(stats[i]);
            }
            put(h, "lastArgsDec", dec);
            put(h, "lastHitMs", stats[5]);
            put(h, "address", "0x" + Long.toHexString(stats[6]));
            put(h, "alive", true);
        } else {
            put(h, "hits", 0L);
            put(h, "alive", false);
        }
        return h;
    }

    private static String addressHex(Entry entry, long[] stats) {
        if (stats != null && stats.length >= 7 && stats[6] > 0) {
            return "0x" + Long.toHexString(stats[6]);
        }
        if (entry.address > 0) {
            return "0x" + Long.toHexString(entry.address);
        }
        return "";
    }

    private static long parseAddress(Object value) {
        if (value == null || value == JSONObject.NULL) {
            return 0L;
        }
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) {
            return 0L;
        }
        try {
            if (text.startsWith("0x") || text.startsWith("0X")) {
                return new java.math.BigInteger(text.substring(2), 16).longValue();
            }
            return Long.parseLong(text);
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static String str(JSONObject o, String key, String def) {
        if (o == null || !o.has(key) || o.isNull(key)) {
            return def;
        }
        return o.optString(key, def);
    }

    private static void put(JSONObject o, String key, Object value) {
        try {
            o.put(key, value);
        } catch (Throwable ignored) {
        }
    }
}
