package top.niunaijun.blackbox.fake.control;

import android.content.pm.PackageInfo;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.core.system.user.BUserInfo;
import top.niunaijun.blackbox.entity.pm.InstallOption;
import top.niunaijun.blackbox.entity.pm.InstallResult;
import top.niunaijun.blackbox.utils.BzFileUtils;

/**
 * Guest lifecycle and multi-instance management for the control API.
 *
 * <p>VirtualRoot stores each guest instance of a package under a virtual Android user
 * ({@code /data/user/<userId>/<package>}). User 0 is the default instance; additional users are
 * created with {@code guests.createUser} and packages can be installed into them with
 * {@code guests.clone} (which re-installs the package's APK for the target user).</p>
 *
 * <ul>
 *   <li>{@code guests.launch} - start a guest's launcher activity (via {@link BlackBoxCore#launchApk}).</li>
 *   <li>{@code guests.stop} - stop all running processes of a guest (BlackBox stop + SIGKILL of
 *       leftover same-UID guest processes discovered through heartbeats).</li>
 *   <li>{@code guests.clearData} - clear cached data / app data / external data or everything
 *       (refuses while the guest is running).</li>
 *   <li>{@code guests.users} / {@code guests.createUser} / {@code guests.deleteUser} - virtual
 *       user (instance) management.</li>
 *   <li>{@code guests.clone} - install an already-installed guest into another virtual user.</li>
 * </ul>
 *
 * <p>All mutating methods are rejected while the control server is read-only.</p>
 */
public final class VirtualRootGuestManager {
    private static final int MAX_USER_ID = 999;

    private VirtualRootGuestManager() {
    }

    // ---------------------------------------------------------------------------------------
    // Launch / stop
    // ---------------------------------------------------------------------------------------

    public static JSONObject launch(JSONObject params) throws ControlException {
        final String pkg = requirePackage(params);
        int userId = params == null ? 0 : params.optInt("userId", 0);
        if (userId < 0) {
            throw ControlException.invalid("userId must be >= 0");
        }
        if (!isInstalled(pkg, userId)) {
            throw ControlException.notFound("guest not installed: " + pkg + " (user " + userId + ")");
        }
        final boolean[] result = new boolean[]{false};
        final Throwable[] error = new Throwable[1];
        runOnMain(new Runnable() {
            @Override
            public void run() {
                try {
                    result[0] = BlackBoxCore.get().launchApk(pkg, userId);
                } catch (Throwable t) {
                    error[0] = t;
                }
            }
        }, 20000L);
        if (error[0] != null) {
            throw new ControlException(ControlException.GUEST_ERROR, "launch failed: "
                    + error[0].getClass().getSimpleName() + ": " + error[0].getMessage());
        }
        if (!result[0]) {
            throw new ControlException(ControlException.GUEST_ERROR, "launch failed: no launch activity "
                    + "found or launch was rejected for " + pkg + " (user " + userId + ")");
        }
        // Give the guest process a moment to start and write its heartbeat (cold starts can take
        // several seconds after a force-stop).
        List<JSONObject> procs = new ArrayList<>();
        long deadline = System.currentTimeMillis() + 8000L;
        while (System.currentTimeMillis() < deadline) {
            procs = processesFor(pkg, userId, "");
            if (!procs.isEmpty()) {
                break;
            }
            sleepQuietly(150L);
        }
        JSONObject out = new JSONObject();
        put(out, "package", pkg);
        put(out, "userId", userId);
        put(out, "launched", true);
        put(out, "running", !procs.isEmpty());
        put(out, "pids", pidsArray(procs));
        put(out, "processes", new JSONArray(procs));
        VirtualRootEvents.inc("guests.launched");
        VirtualRootEvents.record("guest.launch", pkg, "launched " + pkg + " user " + userId
                + " pids=" + pidsArray(procs));
        return out;
    }

    public static JSONObject stop(JSONObject params) throws ControlException {
        final String pkg = requirePackage(params);
        final int userId = params == null ? 0 : params.optInt("userId", 0);
        if (userId < 0) {
            throw ControlException.invalid("userId must be >= 0");
        }
        final String procFilter = params == null ? "" : params.optString("process", "").trim();
        final int myPid = android.os.Process.myPid();
        List<JSONObject> before = processesFor(pkg, userId, procFilter);
        final java.util.Set<Integer> ownedBpids = new TreeSet<>();
        for (JSONObject p : before) {
            int bp = p.optInt("bpid", -1);
            if (bp >= 0) {
                ownedBpids.add(bp);
            }
        }
        final Throwable[] serviceError = new Throwable[1];
        runOnMain(new Runnable() {
            @Override
            public void run() {
                try {
                    BlackBoxCore.get().stopPackage(pkg, userId);
                } catch (Throwable t) {
                    serviceError[0] = t;
                }
            }
        }, 10000L);
        // Same-UID guest processes can be signalled directly; make sure none survive. A guest that
        // is killed while still starting can respawn briefly (a late child, or a BlackBox process
        // slot that restarts before it writes its first heartbeat). Keep checking for a short quiet
        // period and also treat not-yet-registered <host>:p<N> processes whose BlackBox slot
        // (bpid) belonged to this guest as respawns.
        List<Integer> killed = new ArrayList<>();
        int quietRounds = 0;
        for (int round = 0; round < 16 && quietRounds < 4; round++) {
            List<JSONObject> remaining = processesFor(pkg, userId, procFilter, ownedBpids);
            if (remaining.isEmpty()) {
                quietRounds++;
                sleepQuietly(300L);
                continue;
            }
            quietRounds = 0;
            boolean signalled = false;
            for (JSONObject p : remaining) {
                int pid = p.optInt("pid", -1);
                if (pid <= 0 || pid == myPid) {
                    continue;
                }
                try {
                    android.os.Process.sendSignal(pid, 9);
                    if (!killed.contains(pid)) {
                        killed.add(pid);
                    }
                    signalled = true;
                } catch (Throwable ignored) {
                }
                int bp = p.optInt("bpid", -1);
                if (bp >= 0) {
                    ownedBpids.add(bp);
                }
            }
            sleepQuietly(250L);
            if (!signalled) {
                quietRounds++;
            }
        }
        List<JSONObject> after = processesFor(pkg, userId, procFilter, ownedBpids);
        JSONArray killedArr = new JSONArray();
        for (Integer pid : killed) {
            killedArr.put(pid);
        }
        JSONObject out = new JSONObject();
        put(out, "package", pkg);
        put(out, "userId", userId);
        put(out, "process", procFilter);
        put(out, "stopped", after.isEmpty());
        put(out, "requested", before.size());
        put(out, "killedPids", killedArr);
        put(out, "remaining", after.size());
        put(out, "remainingProcesses", new JSONArray(after));
        if (serviceError[0] != null) {
            put(out, "serviceWarning", serviceError[0].getClass().getSimpleName() + ": " + serviceError[0].getMessage());
        }
        VirtualRootEvents.inc("guests.stopped");
        VirtualRootEvents.record("guest.stop", pkg, "stopped " + pkg + " user " + userId
                + " killed=" + killedArr + " remaining=" + after.size());
        return out;
    }

    // ---------------------------------------------------------------------------------------
    // Clear data
    // ---------------------------------------------------------------------------------------

    public static JSONObject clearData(JSONObject params) throws ControlException {
        final String pkg = requirePackage(params);
        final int userId = params == null ? 0 : params.optInt("userId", 0);
        if (userId < 0) {
            throw ControlException.invalid("userId must be >= 0");
        }
        String scope = params == null ? "all" : params.optString("scope", "all").trim().toLowerCase(Locale.US);
        if (!"all".equals(scope) && !"data".equals(scope) && !"external".equals(scope) && !"cache".equals(scope)) {
            throw ControlException.invalid("scope must be one of: all, data, external, cache");
        }
        if (!isInstalled(pkg, userId)) {
            throw ControlException.notFound("guest not installed: " + pkg + " (user " + userId + ")");
        }
        List<JSONObject> running = processesFor(pkg, userId, "");
        if (!running.isEmpty()) {
            throw new ControlException(ControlException.GUEST_ERROR,
                    "guest is running (pids " + pidsArray(running) + "); stop it first with guests.stop");
        }
        File dataDir = BEnvironment.getDataDir(pkg, userId);
        File deDir = BEnvironment.getDeDataDir(pkg, userId);
        File extDir = BEnvironment.getExternalDataDir(pkg, userId);
        long freed = 0L;
        JSONArray cleared = new JSONArray();
        if ("all".equals(scope)) {
            freed += dirSize(dataDir) + dirSize(deDir) + dirSize(extDir);
            final Throwable[] error = new Throwable[1];
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    try {
                        BlackBoxCore.get().clearPackage(pkg, userId);
                    } catch (Throwable t) {
                        error[0] = t;
                    }
                }
            }, 20000L);
            if (error[0] != null) {
                throw new ControlException(ControlException.GUEST_ERROR, "clear failed: "
                        + error[0].getClass().getSimpleName() + ": " + error[0].getMessage());
            }
            cleared.put(dataDir.getAbsolutePath());
            cleared.put(deDir.getAbsolutePath());
            cleared.put(extDir.getAbsolutePath());
        } else if ("data".equals(scope)) {
            freed += dirSize(dataDir) + dirSize(deDir);
            BzFileUtils.deleteDir(dataDir);
            BzFileUtils.deleteDir(deDir);
            // Recreate the standard skeleton so the guest can start again cleanly.
            BzFileUtils.mkdirs(dataDir);
            BzFileUtils.mkdirs(BEnvironment.getDataCacheDir(pkg, userId));
            BzFileUtils.mkdirs(BEnvironment.getDataFilesDir(pkg, userId));
            BzFileUtils.mkdirs(BEnvironment.getDataDatabasesDir(pkg, userId));
            BzFileUtils.mkdirs(deDir);
            cleared.put(dataDir.getAbsolutePath());
            cleared.put(deDir.getAbsolutePath());
        } else if ("external".equals(scope)) {
            freed += dirSize(extDir);
            BzFileUtils.deleteDir(extDir);
            BzFileUtils.mkdirs(extDir);
            cleared.put(extDir.getAbsolutePath());
        } else {
            File[] caches = new File[]{
                    new File(dataDir, "cache"),
                    new File(dataDir, "code_cache"),
                    new File(extDir, "cache"),
                    new File(extDir, "code_cache"),
            };
            for (File dir : caches) {
                freed += dirSize(dir);
                BzFileUtils.deleteDir(dir);
                BzFileUtils.mkdirs(dir);
                cleared.put(dir.getAbsolutePath());
            }
        }
        JSONObject out = new JSONObject();
        put(out, "package", pkg);
        put(out, "userId", userId);
        put(out, "scope", scope);
        put(out, "cleared", cleared);
        put(out, "bytesFreed", freed);
        put(out, "clearedAt", System.currentTimeMillis());
        VirtualRootEvents.inc("guests.clearedData");
        VirtualRootEvents.record("guest.clearData", pkg, "cleared " + scope + " data for " + pkg
                + " user " + userId + " (" + freed + " bytes)");
        return out;
    }

    // ---------------------------------------------------------------------------------------
    // Virtual users (instances)
    // ---------------------------------------------------------------------------------------

    public static JSONObject users(JSONObject params) throws ControlException {
        JSONArray arr = new JSONArray();
        List<BUserInfo> list = null;
        try {
            list = BlackBoxCore.get().getUsers();
        } catch (Throwable t) {
            throw new ControlException(ControlException.GUEST_ERROR, "cannot list users: "
                    + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
        int current = currentVirtualUserId();
        if (list != null) {
            for (BUserInfo u : list) {
                if (u == null) {
                    continue;
                }
                JSONObject o = new JSONObject();
                put(o, "id", u.id);
                put(o, "status", u.status == null ? "" : u.status.name());
                put(o, "name", u.name == null ? "" : u.name);
                put(o, "createTime", u.createTime);
                put(o, "current", u.id == current);
                try {
                    List<PackageInfo> pkgs = BlackBoxCore.get().getInstalledPackages(0, u.id);
                    put(o, "guestCount", pkgs == null ? 0 : pkgs.size());
                } catch (Throwable ignored) {
                    put(o, "guestCount", -1);
                }
                put(o, "dataRoot", safePath(BEnvironment.getUserDir(u.id)));
                put(o, "externalRoot", safePath(BEnvironment.getExternalUserDir(u.id)));
                arr.put(o);
            }
        }
        JSONObject out = new JSONObject();
        put(out, "users", arr);
        put(out, "count", arr.length());
        put(out, "currentUserId", current);
        return out;
    }

    public static JSONObject createUser(JSONObject params) throws ControlException {
        int userId = params == null ? -1 : params.optInt("userId", -1);
        if (userId < 1 || userId > MAX_USER_ID) {
            throw ControlException.invalid("userId must be between 1 and " + MAX_USER_ID);
        }
        boolean existed = userExists(userId);
        if (!existed) {
            BUserInfo info = null;
            try {
                info = BlackBoxCore.get().createUser(userId);
            } catch (Throwable t) {
                throw new ControlException(ControlException.GUEST_ERROR, "createUser failed: "
                        + t.getClass().getSimpleName() + ": " + t.getMessage());
            }
            if (info == null && !userExists(userId)) {
                throw new ControlException(ControlException.GUEST_ERROR, "createUser failed for user " + userId);
            }
        }
        JSONObject out = userJson(userId);
        put(out, "created", !existed);
        put(out, "existed", existed);
        if (!existed) {
            VirtualRootEvents.inc("guests.usersCreated");
            VirtualRootEvents.record("guest.createUser", "", "created virtual user " + userId);
        }
        return out;
    }

    public static JSONObject deleteUser(JSONObject params) throws ControlException {
        int userId = params == null ? -1 : params.optInt("userId", -1);
        if (userId < 1 || userId > MAX_USER_ID) {
            throw ControlException.invalid("userId must be between 1 and " + MAX_USER_ID
                    + " (user 0 cannot be deleted)");
        }
        if (!userExists(userId)) {
            throw ControlException.notFound("user does not exist: " + userId);
        }
        try {
            BlackBoxCore.get().deleteUser(userId);
        } catch (Throwable t) {
            throw new ControlException(ControlException.GUEST_ERROR, "deleteUser failed: "
                    + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
        JSONObject out = new JSONObject();
        put(out, "userId", userId);
        put(out, "deleted", true);
        put(out, "stillExists", userExists(userId));
        VirtualRootEvents.inc("guests.usersDeleted");
        VirtualRootEvents.record("guest.deleteUser", "", "deleted virtual user " + userId);
        return out;
    }

    // ---------------------------------------------------------------------------------------
    // Clone (install a guest into another virtual user)
    // ---------------------------------------------------------------------------------------

    public static JSONObject clone(JSONObject params) throws ControlException {
        String pkg = requirePackage(params);
        int from = params == null ? 0 : params.optInt("fromUserId", 0);
        int to = params == null ? -1 : params.optInt("toUserId", -1);
        if (from < 0) {
            throw ControlException.invalid("fromUserId must be >= 0");
        }
        if (to < 0) {
            throw ControlException.invalid("toUserId is required");
        }
        if (to == from) {
            throw ControlException.invalid("toUserId must differ from fromUserId");
        }
        if (pkg.equals(safeHostPkg())) {
            throw ControlException.invalid("cannot clone the host package");
        }
        if (!isInstalled(pkg, from)) {
            throw ControlException.notFound("guest not installed: " + pkg + " (user " + from + ")");
        }
        if (!userExists(to)) {
            throw ControlException.notFound("user " + to + " does not exist; create it first with guests.createUser");
        }
        if (isInstalled(pkg, to)) {
            throw ControlException.invalid("guest already installed: " + pkg + " (user " + to + ")");
        }
        String apkPath = findSourceApk(pkg, from);
        if (apkPath == null) {
            throw ControlException.notFound("cannot locate the source APK for " + pkg
                    + " (checked the virtual data/app copy, the guest package record and the host package manager)");
        }
        File apk = new File(apkPath);
        if (!apk.isFile() || !apk.canRead()) {
            throw new ControlException(ControlException.GUEST_ERROR, "source APK is not readable: " + apkPath);
        }
        InstallResult result;
        try {
            result = BlackBoxCore.getBPackageManager().installPackageAsUser(
                    apkPath, InstallOption.installBySystem(), to);
        } catch (Throwable t) {
            throw new ControlException(ControlException.GUEST_ERROR, "clone failed: "
                    + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
        if (result == null || !result.success) {
            throw new ControlException(ControlException.GUEST_ERROR, "clone failed: "
                    + (result == null || result.msg == null ? "unknown install error" : result.msg));
        }
        boolean installed = isInstalled(pkg, to);
        JSONObject out = new JSONObject();
        put(out, "package", pkg);
        put(out, "fromUserId", from);
        put(out, "toUserId", to);
        put(out, "cloned", installed);
        put(out, "installed", installed);
        put(out, "apkPath", apkPath);
        put(out, "apkBytes", apk.length());
        put(out, "installMessage", result.msg == null ? "" : result.msg);
        put(out, "dataRoot", safePath(BEnvironment.getDataDir(pkg, to)));
        put(out, "externalDataRoot", safePath(BEnvironment.getExternalDataDir(pkg, to)));
        VirtualRootEvents.inc("guests.cloned");
        VirtualRootEvents.record("guest.clone", pkg, "cloned " + pkg + " from user " + from
                + " to user " + to + " installed=" + installed);
        return out;
    }

    // ---------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------

    private static String requirePackage(JSONObject params) throws ControlException {
        String pkg = params == null ? "" : params.optString("package", "");
        if (pkg == null || pkg.trim().isEmpty()) {
            throw ControlException.invalid("package is required");
        }
        return pkg.trim();
    }

    private static String safeHostPkg() {
        try {
            return BlackBoxCore.getHostPkg();
        } catch (Throwable t) {
            return "";
        }
    }

    private static boolean isInstalled(String pkg, int userId) {
        try {
            return BlackBoxCore.get().isInstalled(pkg, userId);
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean userExists(int userId) {
        try {
            List<BUserInfo> list = BlackBoxCore.get().getUsers();
            if (list != null) {
                for (BUserInfo u : list) {
                    if (u != null && u.id == userId) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static int currentVirtualUserId() {
        try {
            int u = BlackBoxCore.getUserId();
            if (u >= 0) {
                return u;
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static JSONObject userJson(int userId) throws ControlException {
        JSONObject o = new JSONObject();
        put(o, "id", userId);
        try {
            List<BUserInfo> list = BlackBoxCore.get().getUsers();
            if (list != null) {
                for (BUserInfo u : list) {
                    if (u != null && u.id == userId) {
                        put(o, "status", u.status == null ? "" : u.status.name());
                        put(o, "name", u.name == null ? "" : u.name);
                        put(o, "createTime", u.createTime);
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        put(o, "dataRoot", safePath(BEnvironment.getUserDir(userId)));
        put(o, "externalRoot", safePath(BEnvironment.getExternalUserDir(userId)));
        return o;
    }

    private static List<JSONObject> processesFor(String pkg, int userId, String procFilter) {
        return processesFor(pkg, userId, procFilter, null);
    }

    private static List<JSONObject> processesFor(String pkg, int userId, String procFilter,
                                                 java.util.Set<Integer> ownedBpids) {
        List<JSONObject> out = new ArrayList<>();
        for (JSONObject p : VirtualRootGuests.runningProcesses()) {
            String gpkg = p.optString("guestPackage", "");
            if (pkg == null || !pkg.equals(gpkg)) {
                // A <host>:p<N> process that has not written a heartbeat yet carries no guest
                // identity; match it by its BlackBox slot only while stopping its owner.
                if (gpkg.isEmpty() && ownedBpids != null && !ownedBpids.isEmpty()
                        && (procFilter == null || procFilter.isEmpty())
                        && ownedBpids.contains(p.optInt("bpid", -1))) {
                    out.add(p);
                }
                continue;
            }
            int pUser = p.optInt("userId", -1);
            if (userId >= 0 && pUser != userId) {
                continue;
            }
            String gp = p.optString("guestProcess", "");
            if (procFilter != null && !procFilter.isEmpty()
                    && !gp.equals(procFilter) && !gp.endsWith(":" + procFilter)) {
                continue;
            }
            int bp = p.optInt("bpid", -1);
            if (bp >= 0 && ownedBpids != null) {
                ownedBpids.add(bp);
            }
            out.add(p);
        }
        return out;
    }

    private static JSONArray pidsArray(List<JSONObject> procs) {
        TreeSet<Integer> pids = new TreeSet<>();
        for (JSONObject p : procs) {
            int pid = p.optInt("pid", -1);
            if (pid > 0) {
                pids.add(pid);
            }
        }
        JSONArray arr = new JSONArray();
        for (Integer pid : pids) {
            arr.put(pid);
        }
        return arr;
    }

    private static void runOnMain(final Runnable task, long timeoutMs) throws ControlException {
        Looper main = Looper.getMainLooper();
        if (main == null || Looper.myLooper() == main) {
            task.run();
            return;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        boolean posted = new Handler(main).post(new Runnable() {
            @Override
            public void run() {
                try {
                    task.run();
                } finally {
                    latch.countDown();
                }
            }
        });
        if (!posted) {
            task.run();
            return;
        }
        try {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                throw new ControlException(ControlException.GUEST_ERROR,
                        "timed out waiting for the main thread (" + timeoutMs + " ms)");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ControlException(ControlException.GUEST_ERROR,
                    "interrupted while waiting for the main thread");
        }
    }

    private static String findSourceApk(String pkg, int fromUserId) {
        try {
            File base = BEnvironment.getBaseApkDir(pkg);
            if (base != null && base.isFile()) {
                return base.getAbsolutePath();
            }
        } catch (Throwable ignored) {
        }
        try {
            List<PackageInfo> pkgs = BlackBoxCore.get().getInstalledPackages(0, fromUserId);
            if (pkgs != null) {
                for (PackageInfo pi : pkgs) {
                    if (pi == null || !pkg.equals(pi.packageName) || pi.applicationInfo == null) {
                        continue;
                    }
                    String sd = pi.applicationInfo.sourceDir;
                    if (sd != null && !sd.isEmpty() && new File(sd).isFile()) {
                        return sd;
                    }
                    String pub = pi.applicationInfo.publicSourceDir;
                    if (pub != null && !pub.isEmpty() && new File(pub).isFile()) {
                        return pub;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            android.content.pm.PackageInfo hostPi = BlackBoxCore.getPackageManager().getPackageInfo(pkg, 0);
            if (hostPi != null && hostPi.applicationInfo != null) {
                String sd = hostPi.applicationInfo.sourceDir;
                if (sd != null && !sd.isEmpty() && new File(sd).isFile()) {
                    return sd;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static long dirSize(File file) {
        if (file == null || !file.exists()) {
            return 0L;
        }
        if (file.isFile()) {
            return file.length();
        }
        long total = 0L;
        File[] children = file.listFiles();
        if (children != null) {
            for (File c : children) {
                total += dirSize(c);
            }
        }
        return total;
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String safePath(File file) {
        if (file == null) {
            return "";
        }
        try {
            return file.getAbsolutePath();
        } catch (Throwable t) {
            return "";
        }
    }

    private static void put(JSONObject o, String key, Object value) {
        try {
            o.put(key, value);
        } catch (Throwable ignored) {
        }
    }
}
