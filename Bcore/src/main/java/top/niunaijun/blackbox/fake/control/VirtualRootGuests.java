package top.niunaijun.blackbox.fake.control;

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.fake.debug.VirtualRootDebugMailbox;

/**
 * Host-side guest registry and process discovery.
 *
 * <p>Every guest process writes a heartbeat file to {@code <files>/vr-debug/guests/<pid>.json}
 * from the in-process debug agent. The host reads those files (plus a fallback scan of
 * ActivityManager for processes named {@code <host>:p<N>}) to enumerate running guests and their
 * processes. Installed guests come from the BlackBox package manager, together with the real
 * host-readable paths of their virtual data / external data / APK directories.</p>
 */
public final class VirtualRootGuests {
    private static final long HEARTBEAT_STALE_MS = 15000L;

    private VirtualRootGuests() {
    }

    public static JSONObject list(int userId) {
        JSONObject out = new JSONObject();
        try {
            List<JSONObject> running = runningProcesses();
            List<JSONObject> guests = new ArrayList<>();
            try {
                List<PackageInfo> packages = BlackBoxCore.get().getInstalledPackages(0, userId);
                if (packages != null) {
                    for (PackageInfo pi : packages) {
                        if (pi == null || pi.packageName == null) {
                            continue;
                        }
                        guests.add(guestJson(pi, userId, running));
                    }
                }
            } catch (Throwable ignored) {
            }
            Collections.sort(guests, new Comparator<JSONObject>() {
                @Override
                public int compare(JSONObject a, JSONObject b) {
                    return a.optString("label", a.optString("package", ""))
                            .compareToIgnoreCase(b.optString("label", b.optString("package", "")));
                }
            });

            JSONArray guestArray = new JSONArray();
            for (JSONObject g : guests) {
                guestArray.put(g);
            }
            JSONArray procArray = new JSONArray();
            for (JSONObject p : running) {
                procArray.put(p);
            }
            put(out, "apiVersion", ControlApi.API_VERSION);
            put(out, "host", hostJson());
            put(out, "userId", userId);
            put(out, "virtualRoot", safePath(BEnvironment.getVirtualRoot()));
            put(out, "externalVirtualRoot", safePath(BEnvironment.getExternalVirtualRoot()));
            put(out, "guests", guestArray);
            put(out, "processes", procArray);
        } catch (Throwable t) {
            put(out, "error", String.valueOf(t));
        }
        return out;
    }

    public static JSONObject hostJson() {
        JSONObject host = new JSONObject();
        try {
            put(host, "package", BlackBoxCore.getHostPkg());
            put(host, "uid", BlackBoxCore.getHostUid());
            put(host, "userId", BlackBoxCore.getHostUserId());
            put(host, "virtualRoot", safePath(BEnvironment.getVirtualRoot()));
            put(host, "externalVirtualRoot", safePath(BEnvironment.getExternalVirtualRoot()));
            put(host, "aliasExternal", safePath(new File(BEnvironment.getVirtualRoot(), "external")));
            put(host, "dataRoot", safePath(BEnvironment.getDataDir(BlackBoxCore.getHostPkg(), 0)));
        } catch (Throwable ignored) {
        }
        return host;
    }

    private static JSONObject guestJson(PackageInfo pi, int userId, List<JSONObject> running) {
        JSONObject g = new JSONObject();
        String pkg = pi.packageName;
        try {
            ApplicationInfo ai = pi.applicationInfo;
            put(g, "package", pkg);
            put(g, "userId", userId);
            put(g, "label", labelOf(pkg, ai));
            put(g, "uid", ai != null ? ai.uid : -1);
            put(g, "versionName", pi.versionName == null ? "" : pi.versionName);
            put(g, "versionCode", pi.versionCode);
            put(g, "apkPath", safePath(BEnvironment.getBaseApkDir(pkg)));
            put(g, "apkExists", BEnvironment.getBaseApkDir(pkg).isFile());
            String sourceDir = ai != null && ai.sourceDir != null ? ai.sourceDir : "";
            put(g, "sourceDir", sourceDir);
            put(g, "sourceDirExists", !sourceDir.isEmpty() && new File(sourceDir).isFile());
            put(g, "dataRoot", safePath(BEnvironment.getDataDir(pkg, userId)));
            put(g, "dataRootExists", BEnvironment.getDataDir(pkg, userId).isDirectory());
            put(g, "externalDataRoot", safePath(BEnvironment.getExternalDataDir(pkg, userId)));
            put(g, "externalRoot", safePath(BEnvironment.getExternalUserDir(userId)));
            put(g, "deDataRoot", safePath(BEnvironment.getDeDataDir(pkg, userId)));
            put(g, "virtualDataPath", "/data/data/" + pkg);
            put(g, "virtualExternalDataPath", "/sdcard/Android/data/" + pkg);
            put(g, "roots", VirtualRootFs.rootsJson(pkg, userId));

            JSONArray procs = new JSONArray();
            JSONArray pids = new JSONArray();
            for (JSONObject p : running) {
                if (pkg.equals(p.optString("guestPackage", "")) && p.optInt("userId", -1) == userId) {
                    procs.put(p);
                    pids.put(p.optInt("pid", -1));
                }
            }
            put(g, "processes", procs);
            put(g, "pids", pids);
            put(g, "running", procs.length() > 0);
            put(g, "state", procs.length() > 0 ? "running" : "stopped");
        } catch (Throwable t) {
            put(g, "error", String.valueOf(t));
        }
        return g;
    }

    private static String labelOf(String pkg, ApplicationInfo ai) {
        try {
            if (ai != null) {
                Context context = BlackBoxCore.getContext();
                if (context != null) {
                    CharSequence label = context.getPackageManager().getApplicationLabel(ai);
                    if (label != null && label.length() > 0) {
                        return label.toString();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return pkg;
    }

    public static JSONObject get(JSONObject params) throws ControlException {
        String pkg = params == null ? "" : params.optString("package", "");
        int userId = params == null ? 0 : params.optInt("userId", 0);
        if (pkg == null || pkg.trim().isEmpty()) {
            throw ControlException.invalid("package is required");
        }
        pkg = pkg.trim();
        JSONObject all = list(userId);
        JSONArray guests = all.optJSONArray("guests");
        if (guests != null) {
            for (int i = 0; i < guests.length(); i++) {
                JSONObject g = guests.optJSONObject(i);
                if (g != null && pkg.equals(g.optString("package", ""))) {
                    return g;
                }
            }
        }
        throw ControlException.notFound("guest not installed: " + pkg);
    }

    public static JSONObject processes(JSONObject params) {
        String pkg = params == null ? "" : params.optString("package", "");
        int userId = params != null && params.has("userId") ? params.optInt("userId", -1) : -1;
        JSONArray arr = new JSONArray();
        for (JSONObject p : runningProcesses()) {
            if (pkg != null && !pkg.isEmpty() && !pkg.equals(p.optString("guestPackage", ""))) {
                continue;
            }
            if (userId >= 0 && p.optInt("userId", -1) != userId) {
                continue;
            }
            arr.put(p);
        }
        JSONObject o = new JSONObject();
        put(o, "processes", arr);
        put(o, "count", arr.length());
        return o;
    }

    public static JSONObject processInfo(int pid) throws ControlException {
        if (pid <= 0) {
            throw ControlException.invalid("pid must be > 0");
        }
        for (JSONObject p : runningProcesses()) {
            if (p.optInt("pid", -1) == pid) {
                put(p, "cmdline", readCmdline(pid));
                return p;
            }
        }
        if (new File("/proc/" + pid).exists()) {
            JSONObject p = new JSONObject();
            put(p, "pid", pid);
            put(p, "guestPackage", "");
            put(p, "guestProcess", "");
            put(p, "userId", -1);
            put(p, "cmdline", readCmdline(pid));
            put(p, "source", "proc");
            return p;
        }
        throw ControlException.notFound("process not found: " + pid);
    }

    /**
     * Enumerates running guest processes using heartbeat files and the ActivityManager fallback.
     */
    public static List<JSONObject> runningProcesses() {
        List<JSONObject> out = new ArrayList<>();
        Map<Integer, JSONObject> byPid = new LinkedHashMap<>();
        long now = System.currentTimeMillis();
        File dir = VirtualRootDebugMailbox.getGuestsDir();
        if (dir != null && dir.isDirectory()) {
            File[] files = dir.listFiles();
            if (files != null) {
                for (File file : files) {
                    if (file == null || !file.isFile() || !file.getName().endsWith(".json")) {
                        continue;
                    }
                    String text = VirtualRootDebugMailbox.readText(file);
                    if (text == null || text.isEmpty()) {
                        continue;
                    }
                    JSONObject hb;
                    try {
                        hb = new JSONObject(text);
                    } catch (Throwable t) {
                        continue;
                    }
                    int pid = hb.optInt("pid", -1);
                    if (pid <= 0) {
                        continue;
                    }
                    if (!new File("/proc/" + pid).exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        file.delete();
                        continue;
                    }
                    long updatedAt = hb.optLong("updatedAt", 0L);
                    JSONObject p = new JSONObject();
                    put(p, "pid", pid);
                    put(p, "bpid", hb.optInt("bpid", -1));
                    put(p, "guestPackage", hb.optString("guestPackage", ""));
                    put(p, "guestProcess", hb.optString("guestProcess", ""));
                    put(p, "userId", hb.optInt("userId", -1));
                    put(p, "buid", hb.optInt("buid", -1));
                    put(p, "cmdline", readCmdline(pid));
                    put(p, "startedAt", hb.optLong("startedAt", 0L));
                    put(p, "updatedAt", updatedAt);
                    put(p, "stale", updatedAt > 0L && now - updatedAt > HEARTBEAT_STALE_MS);
                    put(p, "source", "heartbeat");
                    put(p, "heartbeatFile", file.getAbsolutePath());
                    byPid.put(pid, p);
                }
            }
        }
        // Fallback: ActivityManager processes named <hostPackage>:p<N> that have not registered yet.
        try {
            Context context = BlackBoxCore.getContext();
            if (context != null) {
                ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
                String prefix = BlackBoxCore.getHostPkg() + ":p";
                if (am != null) {
                    List<ActivityManager.RunningAppProcessInfo> running = am.getRunningAppProcesses();
                    if (running != null) {
                        for (ActivityManager.RunningAppProcessInfo info : running) {
                            if (info == null || info.processName == null || !info.processName.startsWith(prefix)) {
                                continue;
                            }
                            if (byPid.containsKey(info.pid)) {
                                continue;
                            }
                            int bpid = -1;
                            try {
                                bpid = Integer.parseInt(info.processName.substring(prefix.length()));
                            } catch (Throwable ignored) {
                            }
                            JSONObject p = new JSONObject();
                            put(p, "pid", info.pid);
                            put(p, "bpid", bpid);
                            put(p, "guestPackage", "");
                            put(p, "guestProcess", "");
                            put(p, "userId", -1);
                            put(p, "cmdline", readCmdline(info.pid));
                            put(p, "stale", false);
                            put(p, "source", "activityManager");
                            byPid.put(info.pid, p);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        out.addAll(byPid.values());
        Collections.sort(out, new Comparator<JSONObject>() {
            @Override
            public int compare(JSONObject a, JSONObject b) {
                return Integer.compare(a.optInt("pid", 0), b.optInt("pid", 0));
            }
        });
        return out;
    }

    public static String readCmdline(int pid) {
        if (pid <= 0) {
            return "";
        }
        FileInputStream in = null;
        try {
            in = new FileInputStream("/proc/" + pid + "/cmdline");
            byte[] buf = new byte[512];
            int n = in.read(buf);
            if (n <= 0) {
                return "";
            }
            String s = new String(buf, 0, n, StandardCharsets.UTF_8);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < s.length(); i++) {
                char ch = s.charAt(i);
                sb.append(ch == '\0' ? ' ' : ch);
            }
            return sb.toString().trim();
        } catch (Throwable t) {
            return "";
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String safePath(File file) {
        if (file == null) {
            return "";
        }
        try {
            return file.getCanonicalPath();
        } catch (Throwable t) {
            return file.getAbsolutePath();
        }
    }

    private static void put(JSONObject o, String key, Object value) {
        try {
            o.put(key, value);
        } catch (Throwable ignored) {
        }
    }
}
