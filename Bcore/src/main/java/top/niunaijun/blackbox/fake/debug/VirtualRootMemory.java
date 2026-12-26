package top.niunaijun.blackbox.fake.debug;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import top.niunaijun.blackbox.core.NativeCore;

/**
 * In-process memory access backend. Runs inside a guest process (driven by
 * {@link VirtualRootDebugAgent}) so it can inspect the guest's own address space without root:
 * region listing, chunked reads, value scans, refinement, and guarded writes.
 *
 * <p>Reads/writes prefer the JNI {@code process_vm_readv/process_vm_writev} helpers and fall back
 * to {@code /proc/self/mem}. All code assumes a 64-bit little-endian process (the only ABIs the
 * app ships). Addresses are returned as JSON numbers and as {@code 0x}-prefixed hex strings.</p>
 *
 * <p>Writes require three independent conditions: {@code allowWrite=true} in the request,
 * {@code confirm="CONFIRM_WRITE"}, and a matching {@code guard} hex string of the bytes currently
 * at the target. The host additionally checks the control config ({@code readOnly=false} and
 * {@code allowMemoryWrite=true}) before forwarding a write request.</p>
 */
public final class VirtualRootMemory {
    public static final int MAX_READ = 65536;
    private static final int SCAN_CHUNK = 1024 * 1024;
    private static final int MAX_SESSIONS = 8;
    private static final long DEFAULT_MAX_MATCHES = 1000000L;
    private static final long HARD_MAX_MATCHES = 5000000L;
    private static final int DEFAULT_PAGE = 100;
    private static final int MAX_PAGE = 2000;
    // ART's moving GC remaps heap pages (and can move/free strings) while a scan is running, so
    // scan hits may no longer be readable by the time a client calls mem.read. Keep the scanned
    // chunk bytes around for matches so a hit can be read straight back (including surrounding
    // bytes) even after the live page has been protected/unmapped.
    private static final long SNAPSHOT_TTL_MS = 10L * 60L * 1000L;
    private static final long SNAPSHOT_MAX_BYTES = 32L * 1024L * 1024L;

    private static final Object LOCK = new Object();
    private static final LinkedHashMap<String, Session> SESSIONS =
            new LinkedHashMap<String, Session>(16, 0.75f, true);
    private static final ArrayList<Snapshot> SNAPSHOTS = new ArrayList<Snapshot>();
    private static long sSnapshotBytes = 0L;
    private static long sIdGen = 0L;

    private VirtualRootMemory() {
    }

    // ---------------------------------------------------------------------------------------
    // Dispatch
    // ---------------------------------------------------------------------------------------

    public static JSONObject handle(String action, JSONObject params) {
        JSONObject out;
        try {
            if ("mem_maps".equals(action)) {
                out = maps(params);
            } else if ("mem_read".equals(action)) {
                out = read(params);
            } else if ("mem_scan".equals(action)) {
                out = scan(params);
            } else if ("mem_refine".equals(action)) {
                out = refine(params);
            } else if ("mem_session".equals(action)) {
                out = session(params);
            } else if ("mem_close".equals(action)) {
                out = closeSession(params);
            } else if ("mem_write".equals(action)) {
                out = write(params);
            } else {
                out = new JSONObject();
                put(out, "error", "unknown memory action: " + action);
            }
        } catch (ControlError e) {
            out = new JSONObject();
            put(out, "error", e.getMessage());
        } catch (Throwable t) {
            out = new JSONObject();
            put(out, "error", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
        put(out, "action", action);
        put(out, "pid", android.os.Process.myPid());
        return out;
    }

    // ---------------------------------------------------------------------------------------
    // Maps
    // ---------------------------------------------------------------------------------------

    static final class MapEntry {
        long start;
        long end;
        long offset;
        String perms = "";
        String dev = "";
        String inode = "";
        String path = "";
        boolean readable;
        boolean writable;
        boolean executable;

        long size() {
            return end - start;
        }
    }

    static List<MapEntry> readMaps() throws IOException {
        List<MapEntry> list = new ArrayList<>();
        BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream("/proc/self/maps"), StandardCharsets.UTF_8));
        try {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] parts = line.trim().split("\\s+", 6);
                if (parts.length < 5) {
                    continue;
                }
                int dash = parts[0].indexOf('-');
                if (dash <= 0) {
                    continue;
                }
                MapEntry e = new MapEntry();
                try {
                    e.start = Long.parseLong(parts[0].substring(0, dash), 16);
                    e.end = Long.parseLong(parts[0].substring(dash + 1), 16);
                } catch (NumberFormatException ex) {
                    continue;
                }
                e.perms = parts[1];
                try {
                    e.offset = Long.parseLong(parts[2], 16);
                } catch (Throwable ignored) {
                }
                e.dev = parts[3];
                e.inode = parts[4];
                e.path = parts.length > 5 ? parts[5].trim() : "";
                e.readable = e.perms.length() > 0 && e.perms.charAt(0) == 'r';
                e.writable = e.perms.length() > 1 && e.perms.charAt(1) == 'w';
                e.executable = e.perms.length() > 2 && e.perms.charAt(2) == 'x';
                list.add(e);
            }
        } finally {
            reader.close();
        }
        return list;
    }

    public static JSONObject maps(JSONObject params) throws ControlError {
        List<MapEntry> maps;
        try {
            maps = readMaps();
        } catch (IOException e) {
            throw new ControlError("cannot read /proc/self/maps: " + e.getMessage());
        }
        String region = str(params, "region", str(params, "filter", str(params, "path", "")));
        String perms = str(params, "perms", "");
        boolean all = params != null && params.optBoolean("all", false);
        long minSize = longVal(params, "minSize", 0L);
        int offset = Math.max(0, intVal(params, "offset", 0));
        int limit = clamp(intVal(params, "limit", 200), 1, 5000);

        List<JSONObject> matched = new ArrayList<>();
        for (int i = 0; i < maps.size(); i++) {
            MapEntry e = maps.get(i);
            if (!all && !e.readable) {
                continue;
            }
            if (region != null && !region.isEmpty() && !e.path.contains(region)) {
                continue;
            }
            if (perms != null && !perms.isEmpty() && !containsPerms(e.perms, perms)) {
                continue;
            }
            if (maxLong(e.size(), 0L) < minSize) {
                continue;
            }
            JSONObject o = new JSONObject();
            put(o, "index", i);
            put(o, "start", e.start);
            put(o, "end", e.end);
            put(o, "startHex", "0x" + Long.toHexString(e.start));
            put(o, "endHex", "0x" + Long.toHexString(e.end));
            put(o, "size", e.size());
            put(o, "perms", e.perms);
            put(o, "readable", e.readable);
            put(o, "writable", e.writable);
            put(o, "executable", e.executable);
            put(o, "offset", e.offset);
            put(o, "dev", e.dev);
            put(o, "inode", e.inode);
            put(o, "path", e.path);
            matched.add(o);
        }
        JSONObject out = new JSONObject();
        JSONArray arr = new JSONArray();
        int end = Math.min(matched.size(), offset + limit);
        for (int i = offset; i < end; i++) {
            arr.put(matched.get(i));
        }
        put(out, "total", matched.size());
        put(out, "offset", offset);
        put(out, "limit", limit);
        put(out, "returned", arr.length());
        put(out, "hasMore", offset + arr.length() < matched.size());
        put(out, "maps", arr);
        return out;
    }

    private static boolean containsPerms(String actual, String required) {
        for (int i = 0; i < required.length(); i++) {
            char c = required.charAt(i);
            if (c == '-' || c == ' ') {
                continue;
            }
            if (actual.indexOf(c) < 0) {
                return false;
            }
        }
        return true;
    }

    // ---------------------------------------------------------------------------------------
    // Read
    // ---------------------------------------------------------------------------------------

    public static JSONObject read(JSONObject params) throws ControlError {
        long addr = longVal(params, "addr", -1L);
        if (addr <= 0 && addr != 0L) {
            throw new ControlError("addr is required");
        }
        if (addr < 0) {
            throw new ControlError("addr must be >= 0");
        }
        int requested = clamp(intVal(params, "length", 256), 1, MAX_READ);
        boolean liveOnly = params != null && params.optBoolean("live", false);
        if (!liveOnly) {
            Snapshot first = null;
            byte[] snapData = new byte[requested];
            int copied = 0;
            while (copied < requested) {
                Snapshot snap = findSnapshot(addr + copied);
                if (snap == null) {
                    break;
                }
                if (first == null) {
                    first = snap;
                }
                int offset = (int) ((addr + copied) - snap.base);
                int take = Math.min(requested - copied, snap.data.length - offset);
                if (take <= 0) {
                    break;
                }
                System.arraycopy(snap.data, offset, snapData, copied, take);
                copied += take;
            }
            if (copied > 0) {
                if (copied != snapData.length) {
                    snapData = Arrays.copyOf(snapData, copied);
                }
                JSONObject out = new JSONObject();
                put(out, "addr", addr);
                put(out, "addrHex", "0x" + Long.toHexString(addr));
                put(out, "requested", copied);
                put(out, "bytesRead", copied);
                put(out, "source", "scan_snapshot");
                put(out, "snapshotAgeMs", Math.max(0L, System.currentTimeMillis() - first.createdAt));
                put(out, "snapshotSessionId", first.sessionId);
                put(out, "region", regionInfo(first));
                put(out, "data", toHex(snapData));
                return out;
            }
        }
        int length = requested;
        List<MapEntry> maps;
        try {
            maps = readMaps();
        } catch (IOException e) {
            throw new ControlError("cannot read /proc/self/maps: " + e.getMessage());
        }
        MapEntry region = findRegion(maps, addr, 1);
        if (region == null || !region.readable) {
            throw new ControlError("address 0x" + Long.toHexString(addr) + " is not in a readable mapping");
        }
        long room = region.end - addr;
        if (length > room) {
            length = (int) Math.min(room, MAX_READ);
        }
        byte[] buf = new byte[length];
        MemIO io = new MemIO();
        int n;
        try {
            n = io.read(addr, buf, 0, length);
        } finally {
            io.close();
        }
        JSONObject out = new JSONObject();
        put(out, "addr", addr);
        put(out, "addrHex", "0x" + Long.toHexString(addr));
        put(out, "requested", length);
        put(out, "bytesRead", n);
        put(out, "source", "live");
        put(out, "region", regionInfo(region));
        if (n > 0) {
            byte[] data = n == length ? buf : Arrays.copyOf(buf, n);
            put(out, "data", toHex(data));
        } else {
            put(out, "data", "");
        }
        return out;
    }

    private static void rememberSnapshot(long base, byte[] buf, int n, String sessionId, MapEntry region) {
        if (n <= 0) {
            return;
        }
        Snapshot snap = new Snapshot();
        snap.base = base;
        snap.data = Arrays.copyOf(buf, n);
        snap.createdAt = System.currentTimeMillis();
        snap.sessionId = sessionId == null ? "" : sessionId;
        snap.regionStart = region.start;
        snap.regionEnd = region.end;
        snap.regionPerms = region.perms == null ? "" : region.perms;
        snap.regionPath = region.path == null ? "" : region.path;
        synchronized (LOCK) {
            pruneSnapshotsLocked(System.currentTimeMillis());
            SNAPSHOTS.add(snap);
            sSnapshotBytes += snap.data.length;
            while (sSnapshotBytes > SNAPSHOT_MAX_BYTES && !SNAPSHOTS.isEmpty()) {
                Snapshot old = SNAPSHOTS.remove(0);
                sSnapshotBytes -= old.data.length;
            }
            if (sSnapshotBytes < 0L) {
                sSnapshotBytes = 0L;
            }
        }
    }

    private static Snapshot findSnapshot(long addr) {
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            for (int i = SNAPSHOTS.size() - 1; i >= 0; i--) {
                Snapshot s = SNAPSHOTS.get(i);
                if (now - s.createdAt > SNAPSHOT_TTL_MS) {
                    SNAPSHOTS.remove(i);
                    sSnapshotBytes -= s.data.length;
                    continue;
                }
                if (addr >= s.base && addr < s.base + s.data.length) {
                    return s;
                }
            }
            if (sSnapshotBytes < 0L) {
                sSnapshotBytes = 0L;
            }
        }
        return null;
    }

    /** Drop snapshots overlapping a freshly written range so later reads see the written bytes. */
    private static void forgetSnapshots(long addr, int length) {
        long end = addr + length;
        synchronized (LOCK) {
            for (int i = SNAPSHOTS.size() - 1; i >= 0; i--) {
                Snapshot s = SNAPSHOTS.get(i);
                long snapEnd = s.base + s.data.length;
                if (s.base < end && addr < snapEnd) {
                    SNAPSHOTS.remove(i);
                    sSnapshotBytes -= s.data.length;
                }
            }
            if (sSnapshotBytes < 0L) {
                sSnapshotBytes = 0L;
            }
        }
    }

    private static void pruneSnapshotsLocked(long now) {
        for (int i = SNAPSHOTS.size() - 1; i >= 0; i--) {
            Snapshot s = SNAPSHOTS.get(i);
            if (now - s.createdAt > SNAPSHOT_TTL_MS) {
                SNAPSHOTS.remove(i);
                sSnapshotBytes -= s.data.length;
            }
        }
        if (sSnapshotBytes < 0L) {
            sSnapshotBytes = 0L;
        }
    }

    // ---------------------------------------------------------------------------------------
    // Scan
    // ---------------------------------------------------------------------------------------

    static final class Pattern {
        String type;
        byte[] bytes;
        String value;
        String encoding = "utf8";
        boolean numeric;
        boolean floating;
    }

    /** Retained bytes of one scanned chunk so stale scan hits remain readable. */
    static final class Snapshot {
        long base;
        byte[] data;
        long createdAt;
        String sessionId = "";
        long regionStart;
        long regionEnd;
        String regionPerms = "";
        String regionPath = "";
    }

    static final class Session {
        String id;
        Pattern pattern;
        long[] addrs = new long[256];
        long[] prev = new long[256];
        byte[][] prevRaw;
        int count;
        long createdAt;
        long lastUsed;
        long scannedBytes;
        int scannedRegions;
        boolean truncated;
        boolean complete;

        void add(long addr, long prevValue) {
            if (count >= addrs.length) {
                int newCap = Math.max(addrs.length * 2, 256);
                addrs = Arrays.copyOf(addrs, newCap);
                prev = Arrays.copyOf(prev, newCap);
            }
            addrs[count] = addr;
            prev[count] = prevValue;
            count++;
        }
    }

    public static JSONObject scan(JSONObject params) throws ControlError {
        Pattern pat = parsePattern(params, null);
        long maxMatches = longVal(params, "maxMatches", DEFAULT_MAX_MATCHES);
        if (maxMatches <= 0) {
            maxMatches = DEFAULT_MAX_MATCHES;
        }
        if (maxMatches > HARD_MAX_MATCHES) {
            maxMatches = HARD_MAX_MATCHES;
        }
        int align = intVal(params, "alignment", 0);
        if (align <= 0) {
            align = pat.numeric ? pat.bytes.length : 1;
        }
        if (align > 64) {
            align = 64;
        }
        long rangeStart = longVal(params, "start", 0L);
        long rangeEnd = longVal(params, "end", Long.MAX_VALUE);
        Range range = new Range(rangeStart, rangeEnd);

        long started = System.currentTimeMillis();
        List<MapEntry> maps;
        try {
            maps = readMaps();
        } catch (IOException e) {
            throw new ControlError("cannot read /proc/self/maps: " + e.getMessage());
        }
        List<MapEntry> regions = selectRegions(maps, params, range);

        Session s = new Session();
        s.id = newSessionId();
        s.pattern = pat;
        s.createdAt = started;
        s.lastUsed = started;

        MemIO io = new MemIO();
        int plen = pat.bytes.length;
        byte[] buf = new byte[SCAN_CHUNK + plen];
        try {
            scanLoop:
            for (MapEntry e : regions) {
                long rs = Math.max(e.start, range.start);
                long re = Math.min(e.end, range.end);
                if (re - rs < plen) {
                    continue;
                }
                s.scannedRegions++;
                long base = rs;
                while (base < re) {
                    long chunkEnd = Math.min(re, base + SCAN_CHUNK);
                    int want = (int) Math.min(re - base, (long) SCAN_CHUNK + plen - 1);
                    int n = io.read(base, buf, 0, want);
                    if (n >= plen) {
                        long maxStart = base + Math.min(chunkEnd - base, (long) n - plen + 1);
                        long a = base;
                        long stopIdx = maxStart - base;
                        int p = 0;
                        if (align > 1) {
                            long rem = a % align;
                            if (rem != 0) {
                                a += align - rem;
                                p = (int) (a - base);
                            }
                        }
                        boolean chunkMatched = false;
                        try {
                            while (p < stopIdx) {
                                if (matchesAt(buf, p, pat.bytes)) {
                                    chunkMatched = true;
                                    long prevRaw = pat.numeric ? rawValue(buf, p, plen) : 0L;
                                    s.add(base + p, prevRaw);
                                    if (s.count >= maxMatches) {
                                        s.truncated = true;
                                        break;
                                    }
                                }
                                p += align;
                            }
                        } finally {
                            if (chunkMatched) {
                                rememberSnapshot(base, buf, n, s.id, e);
                            }
                        }
                        if (s.truncated) {
                            break scanLoop;
                        }
                        s.scannedBytes += Math.min(chunkEnd - base, (long) n);
                    }
                    base = chunkEnd;
                }
            }
        } finally {
            io.close();
        }
        s.complete = !s.truncated;
        s.lastUsed = System.currentTimeMillis();
        putSession(s);
        return page(s, params, started);
    }

    static final class Range {
        final long start;
        final long end;

        Range(long start, long end) {
            this.start = start;
            this.end = end;
        }
    }

    private static List<MapEntry> selectRegions(List<MapEntry> maps, JSONObject params, Range range) {
        String region = str(params, "region", str(params, "filter", ""));
        boolean writableOnly = params != null && params.optBoolean("writableOnly", false);
        boolean includeSpecial = params != null && params.optBoolean("includeSpecial", false);
        List<MapEntry> out = new ArrayList<>();
        for (MapEntry e : maps) {
            if (!e.readable || e.end <= e.start) {
                continue;
            }
            if (!includeSpecial && isSpecial(e.path)) {
                continue;
            }
            if (writableOnly && !e.writable) {
                continue;
            }
            if (region != null && !region.isEmpty() && !e.path.contains(region)) {
                continue;
            }
            if (e.end <= range.start || e.start >= range.end) {
                continue;
            }
            out.add(e);
        }
        return out;
    }

    private static boolean isSpecial(String path) {
        return "[vvar]".equals(path) || "[vvar_vclock]".equals(path) || "[vsyscall]".equals(path)
                || "[vdso]".equals(path) || "[uprobes]".equals(path);
    }

    public static JSONObject refine(JSONObject params) throws ControlError {
        String sessionId = str(params, "sessionId", str(params, "session", ""));
        Session old = getSession(sessionId);
        if (old == null) {
            throw new ControlError("unknown or closed session: " + sessionId);
        }
        String mode = str(params, "mode", "eq").toLowerCase(Locale.US);
        if ("equal".equals(mode) || "=".equals(mode)) {
            mode = "eq";
        } else if ("notequal".equals(mode) || "!=".equals(mode)) {
            mode = "ne";
        } else if ("gt".equals(mode)) {
            mode = "greater";
        } else if ("lt".equals(mode)) {
            mode = "less";
        }
        boolean eqLike = "eq".equals(mode) || "ne".equals(mode);
        boolean byteMode = "changed".equals(mode) || "unchanged".equals(mode);
        boolean numericMode = "increased".equals(mode) || "decreased".equals(mode)
                || "greater".equals(mode) || "less".equals(mode);
        if (!eqLike && !byteMode && !numericMode) {
            throw new ControlError("unsupported refine mode: " + mode);
        }
        if (!old.pattern.numeric && !eqLike && !byteMode) {
            throw new ControlError("mode " + mode + " requires a numeric scan type");
        }

        Pattern newPat = null;
        Pattern threshold = null;
        if (eqLike) {
            newPat = parsePattern(params, old.pattern.type);
            if (old.pattern.numeric && newPat.bytes.length != old.pattern.bytes.length) {
                throw new ControlError("refine type/size must match the original scan");
            }
        } else if ("greater".equals(mode) || "less".equals(mode)) {
            threshold = parsePattern(params, old.pattern.type);
        }

        long started = System.currentTimeMillis();
        Pattern pattern = newPat != null ? newPat : old.pattern;
        int size = pattern.bytes.length;

        Session ns = new Session();
        ns.id = newSessionId();
        ns.pattern = pattern;
        ns.createdAt = started;
        if (byteMode) {
            ns.prevRaw = new byte[256][];
        }

        MemIO io = new MemIO();
        byte[] cur = new byte[size];
        try {
            for (int i = 0; i < old.count; i++) {
                long addr = old.addrs[i];
                int n = io.read(addr, cur, 0, size);
                if (n < size) {
                    continue;
                }
                boolean keep = false;
                long curRaw = 0L;
                if (eqLike) {
                    boolean same = regionEquals(cur, 0, newPat.bytes);
                    keep = "eq".equals(mode) == same;
                    curRaw = pattern.numeric ? rawValue(cur, 0, size) : 0L;
                } else if (byteMode) {
                    byte[] prevBytes = null;
                    if (old.prevRaw != null && i < old.prevRaw.length) {
                        prevBytes = old.prevRaw[i];
                    }
                    if (prevBytes == null) {
                        prevBytes = old.pattern.bytes;
                    }
                    boolean same = regionEquals(cur, 0, prevBytes);
                    keep = "unchanged".equals(mode) == same;
                    curRaw = pattern.numeric ? rawValue(cur, 0, size) : 0L;
                } else {
                    curRaw = rawValue(cur, 0, size);
                    long prevRaw = old.prev[i];
                    long thresholdRaw = threshold != null ? rawValue(threshold.bytes, 0, threshold.bytes.length) : 0L;
                    keep = compareNumeric(pattern, curRaw, prevRaw, thresholdRaw, mode);
                }
                if (keep) {
                    int idx = ns.count;
                    ns.add(addr, curRaw);
                    if (ns.prevRaw != null) {
                        if (idx >= ns.prevRaw.length) {
                            ns.prevRaw = Arrays.copyOf(ns.prevRaw, Math.max(ns.prevRaw.length * 2, idx + 1));
                        }
                        ns.prevRaw[idx] = Arrays.copyOf(cur, size);
                    }
                    if (ns.count >= HARD_MAX_MATCHES) {
                        ns.truncated = true;
                        break;
                    }
                }
            }
        } finally {
            io.close();
        }
        ns.complete = !ns.truncated;
        ns.lastUsed = System.currentTimeMillis();

        synchronized (LOCK) {
            SESSIONS.put(ns.id, ns);
            trimSessions();
            SESSIONS.remove(old.id);
        }
        return page(ns, params, started);
    }

    private static boolean compareNumeric(Pattern pat, long curRaw, long prevRaw, long thresholdRaw,
                                          String mode) {
        if (pat.floating) {
            double c;
            double p;
            if ("float".equals(pat.type)) {
                c = Float.intBitsToFloat((int) curRaw);
                p = "greater".equals(mode) || "less".equals(mode)
                        ? Float.intBitsToFloat((int) thresholdRaw)
                        : Float.intBitsToFloat((int) prevRaw);
            } else {
                c = Double.longBitsToDouble(curRaw);
                p = "greater".equals(mode) || "less".equals(mode)
                        ? Double.longBitsToDouble(thresholdRaw)
                        : Double.longBitsToDouble(prevRaw);
            }
            if (Double.isNaN(c) || Double.isNaN(p)) {
                return false;
            }
            if ("increased".equals(mode) || "greater".equals(mode)) {
                return c > p;
            }
            if ("decreased".equals(mode) || "less".equals(mode)) {
                return c < p;
            }
            return false;
        }
        long c = signExtend(curRaw, pat.bytes.length);
        if ("greater".equals(mode) || "less".equals(mode)) {
            long t = signExtend(thresholdRaw, pat.bytes.length);
            return "greater".equals(mode) ? c > t : c < t;
        }
        long p = signExtend(prevRaw, pat.bytes.length);
        if ("increased".equals(mode)) {
            return c > p;
        }
        if ("decreased".equals(mode)) {
            return c < p;
        }
        return false;
    }

    public static JSONObject session(JSONObject params) throws ControlError {
        String id = str(params, "sessionId", str(params, "session", ""));
        Session s = getSession(id);
        if (s == null) {
            throw new ControlError("unknown or closed session: " + id);
        }
        return page(s, params, System.currentTimeMillis());
    }

    public static JSONObject closeSession(JSONObject params) throws ControlError {
        String id = str(params, "sessionId", str(params, "session", ""));
        boolean removed;
        synchronized (LOCK) {
            removed = SESSIONS.remove(id) != null;
        }
        JSONObject o = new JSONObject();
        put(o, "sessionId", id);
        put(o, "closed", removed);
        return o;
    }

    private static JSONObject page(Session s, JSONObject params, long started) {
        int offset = Math.max(0, intVal(params, "offset", 0));
        int limit = clamp(intVal(params, "limit", DEFAULT_PAGE), 1, MAX_PAGE);
        int end = Math.min(s.count, offset + limit);
        JSONArray arr = new JSONArray();
        for (int i = offset; i < end; i++) {
            JSONObject m = new JSONObject();
            long addr = s.addrs[i];
            put(m, "addr", addr);
            put(m, "addrHex", "0x" + Long.toHexString(addr));
            arr.put(m);
        }
        JSONObject out = new JSONObject();
        put(out, "sessionId", s.id);
        put(out, "type", s.pattern.type);
        put(out, "value", s.pattern.value);
        put(out, "encoding", s.pattern.encoding);
        put(out, "total", s.count);
        put(out, "offset", offset);
        put(out, "limit", limit);
        put(out, "returned", arr.length());
        put(out, "hasMore", offset + arr.length() < s.count);
        put(out, "complete", s.complete);
        put(out, "truncated", s.truncated);
        put(out, "scannedBytes", s.scannedBytes);
        put(out, "scannedRegions", s.scannedRegions);
        put(out, "elapsedMs", Math.max(0L, System.currentTimeMillis() - started));
        put(out, "matches", arr);
        return out;
    }

    // ---------------------------------------------------------------------------------------
    // Write (guarded)
    // ---------------------------------------------------------------------------------------

    public static JSONObject write(JSONObject params) throws ControlError {
        if (params == null || !params.optBoolean("allowWrite", false)) {
            throw new ControlError("memory writes are disabled (allowWrite must be true)");
        }
        if (!"CONFIRM_WRITE".equals(str(params, "confirm", ""))) {
            throw new ControlError("confirm must be the literal string CONFIRM_WRITE");
        }
        long addr = longVal(params, "addr", -1L);
        if (addr <= 0) {
            throw new ControlError("addr must be > 0");
        }
        String guardText = str(params, "guard", "");
        byte[] guard = decodeHex(guardText);
        if (guard == null || guard.length == 0) {
            throw new ControlError("guard (hex bytes currently at addr) is required");
        }
        byte[] data;
        if (params.has("data") && !params.isNull("data")) {
            data = decodeHex(str(params, "data", ""));
            if (data == null) {
                throw new ControlError("data must be valid hex bytes");
            }
        } else {
            Pattern pat = parsePattern(params, null);
            data = pat.bytes;
        }
        if (data.length == 0) {
            throw new ControlError("no data to write");
        }
        if (data.length > 4096) {
            throw new ControlError("write is limited to 4096 bytes per call");
        }
        if (data.length != guard.length) {
            throw new ControlError("guard length (" + guard.length + ") must equal data length (" + data.length + ")");
        }
        if (addr > Long.MAX_VALUE - data.length) {
            throw new ControlError("address range overflows");
        }
        List<MapEntry> maps;
        try {
            maps = readMaps();
        } catch (IOException e) {
            throw new ControlError("cannot read /proc/self/maps: " + e.getMessage());
        }
        MapEntry region = findRegion(maps, addr, data.length);
        if (region == null || !region.writable) {
            throw new ControlError("address range 0x" + Long.toHexString(addr) + " + " + data.length
                    + " is not inside a writable mapping");
        }
        MemIO io = new MemIO();
        try {
            byte[] before = new byte[data.length];
            int n = io.read(addr, before, 0, before.length);
            if (n < before.length) {
                throw new ControlError("unable to read current bytes at 0x" + Long.toHexString(addr));
            }
            if (!regionEquals(before, 0, guard)) {
                throw new ControlError("guard mismatch: current=" + toHex(before));
            }
            int written = io.write(addr, data, 0, data.length);
            if (written != data.length) {
                throw new ControlError("write failed (wrote " + written + " of " + data.length + " bytes)");
            }
            byte[] after = new byte[data.length];
            int rn = io.read(addr, after, 0, after.length);
            boolean verified = rn == after.length && regionEquals(after, 0, data);
            if (!verified) {
                throw new ControlError("write verification failed: after=" + toHex(after));
            }
            forgetSnapshots(addr, data.length);
            JSONObject out = new JSONObject();
            put(out, "addr", addr);
            put(out, "addrHex", "0x" + Long.toHexString(addr));
            put(out, "length", data.length);
            put(out, "before", toHex(before));
            put(out, "after", toHex(after));
            put(out, "written", written);
            put(out, "verified", true);
            put(out, "region", regionInfo(region));
            return out;
        } finally {
            io.close();
        }
    }

    // ---------------------------------------------------------------------------------------
    // Pattern parsing
    // ---------------------------------------------------------------------------------------

    private static Pattern parsePattern(JSONObject params, String forcedType) throws ControlError {
        String type = forcedType != null ? forcedType : canonicalType(str(params, "type", "dword"));
        String value = str(params, "value", "");
        Pattern p = new Pattern();
        p.type = type;
        p.value = value == null ? "" : value.trim();
        if (p.value.isEmpty() && !"string".equals(type) && !"hex".equals(type)) {
            throw new ControlError("value is required");
        }
        try {
            if ("byte".equals(type) || "word".equals(type) || "dword".equals(type) || "qword".equals(type)) {
                int size = "byte".equals(type) ? 1 : "word".equals(type) ? 2 : "dword".equals(type) ? 4 : 8;
                BigInteger bi = parseBig(p.value);
                long raw = bi.longValue();
                if (size < 8) {
                    raw &= (1L << (size * 8)) - 1L;
                }
                p.bytes = encodeLe(raw, size);
                p.numeric = true;
                p.floating = false;
            } else if ("float".equals(type)) {
                int bits;
                if (isHexLiteral(p.value)) {
                    bits = (int) parseBig(p.value).longValue();
                } else {
                    bits = Float.floatToRawIntBits(Float.parseFloat(p.value));
                }
                p.bytes = encodeLe(bits & 0xFFFFFFFFL, 4);
                p.numeric = true;
                p.floating = true;
            } else if ("double".equals(type)) {
                long bits;
                if (isHexLiteral(p.value)) {
                    bits = parseBig(p.value).longValue();
                } else {
                    bits = Double.doubleToRawLongBits(Double.parseDouble(p.value));
                }
                p.bytes = encodeLe(bits, 8);
                p.numeric = true;
                p.floating = true;
            } else if ("string".equals(type)) {
                String enc = str(params, "encoding", "utf8").toLowerCase(Locale.US);
                Charset cs;
                if ("utf16le".equals(enc) || "utf-16le".equals(enc) || "utf16".equals(enc) || "utf-16".equals(enc)) {
                    cs = StandardCharsets.UTF_16LE;
                    p.encoding = "utf16le";
                } else if ("utf16be".equals(enc) || "utf-16be".equals(enc)) {
                    cs = StandardCharsets.UTF_16BE;
                    p.encoding = "utf16be";
                } else {
                    cs = StandardCharsets.UTF_8;
                    p.encoding = "utf8";
                }
                p.bytes = p.value.getBytes(cs);
                p.numeric = false;
            } else {
                byte[] bytes = decodeHex(p.value);
                if (bytes == null) {
                    throw new ControlError("hex value must contain an even number of hex digits");
                }
                p.bytes = bytes;
                p.numeric = false;
                p.encoding = "hex";
            }
        } catch (NumberFormatException e) {
            throw new ControlError("invalid " + type + " value: " + p.value);
        }
        if (p.bytes.length == 0) {
            throw new ControlError("value must not be empty");
        }
        if (p.bytes.length > 4096) {
            throw new ControlError("search pattern is limited to 4096 bytes");
        }
        return p;
    }

    private static String canonicalType(String raw) throws ControlError {
        String t = raw == null ? "" : raw.trim().toLowerCase(Locale.US);
        if ("byte".equals(t) || "int8".equals(t) || "u8".equals(t) || "i8".equals(t)) {
            return "byte";
        }
        if ("word".equals(t) || "int16".equals(t) || "short".equals(t) || "u16".equals(t) || "i16".equals(t)) {
            return "word";
        }
        if ("dword".equals(t) || "int32".equals(t) || "int".equals(t) || "u32".equals(t)
                || "i32".equals(t) || "uint".equals(t)) {
            return "dword";
        }
        if ("qword".equals(t) || "int64".equals(t) || "long".equals(t) || "u64".equals(t) || "i64".equals(t)) {
            return "qword";
        }
        if ("float".equals(t)) {
            return "float";
        }
        if ("double".equals(t)) {
            return "double";
        }
        if ("string".equals(t) || "str".equals(t) || "utf8".equals(t) || "utf-8".equals(t)
                || "utf16".equals(t) || "utf16le".equals(t) || "utf-16le".equals(t) || "utf16be".equals(t)) {
            return "string";
        }
        if ("hex".equals(t) || "bytes".equals(t) || "raw".equals(t) || "aob".equals(t)) {
            return "hex";
        }
        throw new ControlError("unsupported value type: " + raw);
    }

    private static boolean isHexLiteral(String s) {
        return s.startsWith("0x") || s.startsWith("0X");
    }

    private static BigInteger parseBig(String value) throws ControlError {
        String s = value == null ? "" : value.trim();
        if (s.isEmpty()) {
            throw new ControlError("value is required");
        }
        boolean neg = s.startsWith("-");
        if (neg) {
            s = s.substring(1).trim();
        }
        try {
            BigInteger bi;
            if (s.startsWith("0x") || s.startsWith("0X")) {
                bi = new BigInteger(s.substring(2).replace("_", ""), 16);
            } else {
                bi = new BigInteger(s.replace("_", ""), 10);
            }
            return neg ? bi.negate() : bi;
        } catch (NumberFormatException e) {
            throw new ControlError("invalid numeric value: " + value);
        }
    }

    private static byte[] encodeLe(long value, int size) {
        byte[] out = new byte[size];
        for (int i = 0; i < size; i++) {
            out[i] = (byte) (value >>> (8 * i));
        }
        return out;
    }

    private static long rawValue(byte[] buf, int off, int size) {
        long v = 0L;
        for (int i = 0; i < size; i++) {
            v |= (buf[off + i] & 0xFFL) << (8 * i);
        }
        return v;
    }

    private static long signExtend(long value, int size) {
        if (size >= 8) {
            return value;
        }
        int shift = 64 - size * 8;
        return (value << shift) >> shift;
    }

    private static boolean matchesAt(byte[] buf, int off, byte[] pat) {
        for (int i = 0; i < pat.length; i++) {
            if (buf[off + i] != pat[i]) {
                return false;
            }
        }
        return true;
    }

    private static boolean regionEquals(byte[] buf, int off, byte[] pat) {
        if (off + pat.length > buf.length) {
            return false;
        }
        for (int i = 0; i < pat.length; i++) {
            if (buf[off + i] != pat[i]) {
                return false;
            }
        }
        return true;
    }

    // ---------------------------------------------------------------------------------------
    // Sessions
    // ---------------------------------------------------------------------------------------

    private static String newSessionId() {
        synchronized (LOCK) {
            sIdGen++;
            return "s" + sIdGen + "-" + Long.toString(System.currentTimeMillis(), 36);
        }
    }

    private static void putSession(Session s) {
        synchronized (LOCK) {
            SESSIONS.put(s.id, s);
            trimSessions();
        }
    }

    private static void trimSessions() {
        synchronized (LOCK) {
            while (SESSIONS.size() > MAX_SESSIONS) {
                Iterator<Map.Entry<String, Session>> it = SESSIONS.entrySet().iterator();
                if (!it.hasNext()) {
                    break;
                }
                it.next();
                it.remove();
            }
        }
    }

    private static Session getSession(String id) {
        if (id == null || id.isEmpty()) {
            return null;
        }
        synchronized (LOCK) {
            Session s = SESSIONS.get(id);
            if (s != null) {
                s.lastUsed = System.currentTimeMillis();
            }
            return s;
        }
    }

    // ---------------------------------------------------------------------------------------
    // Memory IO
    // ---------------------------------------------------------------------------------------

    static final class MemIO implements Closeable {
        private RandomAccessFile readRaf;
        private RandomAccessFile writeRaf;
        private FileChannel readCh;
        private FileChannel writeCh;

        int read(long addr, byte[] buf, int off, int len) {
            try {
                int n = NativeCore.readMemory(addr, buf, off, len);
                if (n >= 0) {
                    return n;
                }
            } catch (Throwable ignored) {
            }
            try {
                if (readCh == null) {
                    readRaf = new RandomAccessFile("/proc/self/mem", "r");
                    readCh = readRaf.getChannel();
                }
                ByteBuffer bb = ByteBuffer.wrap(buf, off, len);
                int total = 0;
                while (bb.hasRemaining()) {
                    int r = readCh.read(bb, addr + total);
                    if (r <= 0) {
                        break;
                    }
                    total += r;
                }
                return total;
            } catch (Throwable t) {
                return 0;
            }
        }

        int write(long addr, byte[] data, int off, int len) {
            try {
                int n = NativeCore.writeMemory(addr, data, off, len);
                if (n >= 0) {
                    return n;
                }
            } catch (Throwable ignored) {
            }
            try {
                if (writeCh == null) {
                    writeRaf = new RandomAccessFile("/proc/self/mem", "rw");
                    writeCh = writeRaf.getChannel();
                }
                ByteBuffer bb = ByteBuffer.wrap(data, off, len);
                int total = 0;
                while (bb.hasRemaining()) {
                    int r = writeCh.write(bb, addr + total);
                    if (r <= 0) {
                        break;
                    }
                    total += r;
                }
                return total;
            } catch (Throwable t) {
                return -1;
            }
        }

        @Override
        public void close() {
            try {
                if (readCh != null) {
                    readCh.close();
                }
            } catch (Throwable ignored) {
            }
            try {
                if (writeCh != null) {
                    writeCh.close();
                }
            } catch (Throwable ignored) {
            }
            readCh = null;
            writeCh = null;
            readRaf = null;
            writeRaf = null;
        }
    }

    private static MapEntry findRegion(List<MapEntry> maps, long addr, int len) {
        long end = addr + len;
        for (MapEntry e : maps) {
            if (addr >= e.start && end <= e.end) {
                return e;
            }
        }
        return null;
    }

    private static JSONObject regionInfo(MapEntry e) {
        JSONObject o = new JSONObject();
        put(o, "start", e.start);
        put(o, "end", e.end);
        put(o, "startHex", "0x" + Long.toHexString(e.start));
        put(o, "endHex", "0x" + Long.toHexString(e.end));
        put(o, "perms", e.perms);
        put(o, "path", e.path);
        return o;
    }

    private static JSONObject regionInfo(Snapshot s) {
        JSONObject o = new JSONObject();
        put(o, "start", s.regionStart);
        put(o, "end", s.regionEnd);
        put(o, "startHex", "0x" + Long.toHexString(s.regionStart));
        put(o, "endHex", "0x" + Long.toHexString(s.regionEnd));
        put(o, "perms", s.regionPerms);
        put(o, "path", s.regionPath);
        put(o, "snapshotStart", s.base);
        put(o, "snapshotEnd", s.base + s.data.length);
        put(o, "snapshotStartHex", "0x" + Long.toHexString(s.base));
        put(o, "snapshotEndHex", "0x" + Long.toHexString(s.base + s.data.length));
        return o;
    }

    // ---------------------------------------------------------------------------------------
    // Formatting / parsing helpers
    // ---------------------------------------------------------------------------------------

    static String toHex(byte[] data) {
        if (data == null) {
            return "";
        }
        char[] digits = "0123456789abcdef".toCharArray();
        char[] out = new char[data.length * 2];
        for (int i = 0; i < data.length; i++) {
            int v = data[i] & 0xFF;
            out[i * 2] = digits[v >>> 4];
            out[i * 2 + 1] = digits[v & 0xF];
        }
        return new String(out);
    }

    static byte[] decodeHex(String text) {
        if (text == null) {
            return null;
        }
        String s = text.trim();
        if (s.startsWith("0x") || s.startsWith("0X")) {
            s = s.substring(2);
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == ':' || c == '-' || c == '_') {
                continue;
            }
            int d = Character.digit(c, 16);
            if (d < 0) {
                return null;
            }
            sb.append(c);
        }
        if (sb.length() == 0 || (sb.length() & 1) != 0) {
            return null;
        }
        byte[] out = new byte[sb.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) ((Character.digit(sb.charAt(i * 2), 16) << 4)
                    | Character.digit(sb.charAt(i * 2 + 1), 16));
        }
        return out;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(value, max));
    }

    private static long maxLong(long a, long b) {
        return Math.max(a, b);
    }

    private static String str(JSONObject o, String key, String def) {
        if (o == null || !o.has(key) || o.isNull(key)) {
            return def;
        }
        Object v = o.opt(key);
        return v == null ? def : String.valueOf(v);
    }

    private static int intVal(JSONObject o, String key, int def) {
        if (o == null || !o.has(key) || o.isNull(key)) {
            return def;
        }
        Object v = o.opt(key);
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        try {
            String s = String.valueOf(v).trim();
            if (s.startsWith("0x") || s.startsWith("0X")) {
                return new BigInteger(s.substring(2), 16).intValue();
            }
            return new BigInteger(s).intValue();
        } catch (Throwable t) {
            return def;
        }
    }

    private static long longVal(JSONObject o, String key, long def) {
        if (o == null || !o.has(key) || o.isNull(key)) {
            return def;
        }
        Object v = o.opt(key);
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        try {
            String s = String.valueOf(v).trim();
            if (s.startsWith("0x") || s.startsWith("0X")) {
                return new BigInteger(s.substring(2), 16).longValue();
            }
            return new BigInteger(s).longValue();
        } catch (Throwable t) {
            return def;
        }
    }

    private static void put(JSONObject o, String key, Object value) {
        try {
            o.put(key, value);
        } catch (Throwable ignored) {
        }
    }

    static final class ControlError extends Exception {
        ControlError(String message) {
            super(message);
        }
    }
}
