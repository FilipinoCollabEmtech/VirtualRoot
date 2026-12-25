package top.niunaijun.blackbox.fake.debug;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Build;
import android.os.Process;
import android.system.Os;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.core.NativeCore;
import top.niunaijun.blackbox.fake.root.FakeRootArtifacts;
import top.niunaijun.blackbox.fake.root.FakeRootManager;
import top.niunaijun.blackbox.fake.root.FakeSuInstaller;

/**
 * In-process introspection / self-test API for VirtualRoot.
 *
 * <p>This class is meant to be called from inside a guest (virtualized) process. It reports what
 * the guest process can currently observe about fake root: identity (Java, libc and Binder), fake
 * {@code su} execution, root properties/Build fields, root artifacts on disk, synthetic root
 * manager packages and spoofed permission checks.</p>
 *
 * <p>It is used by the guest-side {@link VirtualRootDebugAgent} (which answers queries from the
 * host Debug Root Console) and can also be called directly by guest code or tests:</p>
 *
 * <pre>
 *     boolean enabled = VirtualRootDebug.isFakeRootEnabled();
 *     String report = VirtualRootDebug.selfTestReport();
 * </pre>
 *
 * <p>All methods are safe to call from any thread and never throw.</p>
 */
public final class VirtualRootDebug {
    public static final int PROTOCOL_VERSION = 1;
    public static final String MAGISK_PACKAGE = "com.topjohnwu.magisk";

    private static final long EXEC_TIMEOUT_MS = 2500L;
    private static final int EXEC_OUTPUT_LIMIT = 8192;

    private VirtualRootDebug() {
    }

    /**
     * Result of a single self-test check.
     */
    public static final class Check {
        public final String name;
        public final String expected;
        public final String actual;
        public final boolean pass;
        /**
         * Informational checks are reported but do not influence the pass/fail summary.
         */
        public final boolean informational;

        public Check(String name, String expected, String actual, boolean pass,
                     boolean informational) {
            this.name = name;
            this.expected = expected;
            this.actual = actual;
            this.pass = pass;
            this.informational = informational;
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("name", name);
                o.put("expected", expected);
                o.put("actual", actual);
                o.put("pass", pass);
                o.put("info", informational);
            } catch (Throwable ignored) {
            }
            return o;
        }

        @Override
        public String toString() {
            if (informational) {
                return "INFO " + name + " = " + actual;
            }
            return (pass ? "PASS " : "FAIL ") + name + " expected=" + expected + " actual=" + actual;
        }
    }

    public static boolean isGuestProcess() {
        try {
            return BActivityThread.isThreadInit() && BActivityThread.currentActivityThread().isInit();
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean isFakeRootEnabled() {
        return FakeRootManager.isEnabled();
    }

    public static boolean isFakeRootApplied() {
        return FakeRootManager.isApplied();
    }

    /**
     * Raw native diagnostics (newline separated {@code key=value} lines) or an {@code error=...}
     * line when the native library is unavailable.
     */
    public static String nativeDiagnostics() {
        try {
            String text = NativeCore.nativeDiagnostics();
            return text == null ? "" : text;
        } catch (Throwable t) {
            return "error=" + t + "\n";
        }
    }

    public static Map<String, String> parseNativeDiagnostics() {
        Map<String, String> out = new LinkedHashMap<>();
        String text = nativeDiagnostics();
        for (String line : text.split("\n")) {
            if (line.isEmpty()) {
                continue;
            }
            int eq = line.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            out.put(line.substring(0, eq), line.substring(eq + 1));
        }
        return out;
    }

    /**
     * Facts about the current process, as observable from inside the guest.
     */
    public static Map<String, String> snapshot() {
        Map<String, String> map = new LinkedHashMap<>();
        try {
            map.put("guestProcess", String.valueOf(isGuestProcess()));
            map.put("pid", String.valueOf(Process.myPid()));
            map.put("sdkInt", String.valueOf(Build.VERSION.SDK_INT));
            map.put("fakeRootEnabled", String.valueOf(FakeRootManager.isEnabled()));
            map.put("fakeRootApplied", String.valueOf(FakeRootManager.isApplied()));
            map.put("fakeRootDefault", String.valueOf(FakeRootManager.DEFAULT_ENABLED));
            map.put("fakeRootAppliedAtMillis", String.valueOf(FakeRootManager.getAppliedAtMillis()));
        } catch (Throwable t) {
            map.put("identity.error", String.valueOf(t));
        }
        try {
            map.put("appPackage", String.valueOf(BActivityThread.getAppPackageName()));
            map.put("appProcess", String.valueOf(BActivityThread.getAppProcessName()));
            map.put("userId", String.valueOf(BActivityThread.getUserId()));
            map.put("buid", String.valueOf(BActivityThread.getBUid()));
        } catch (Throwable t) {
            map.put("bactivity.error", String.valueOf(t));
        }
        try {
            map.put("hostPackage", String.valueOf(BlackBoxCore.getHostPkg()));
            map.put("hostUid", String.valueOf(BlackBoxCore.getHostUid()));
            map.put("hostUserId", String.valueOf(BlackBoxCore.getHostUserId()));
        } catch (Throwable t) {
            map.put("host.error", String.valueOf(t));
        }
        try {
            map.put("process.myUid", String.valueOf(Process.myUid()));
            map.put("os.getuid", String.valueOf(Os.getuid()));
            map.put("os.geteuid", String.valueOf(Os.geteuid()));
            map.put("os.getgid", String.valueOf(Os.getgid()));
            map.put("os.getegid", String.valueOf(Os.getegid()));
            map.put("binder.getCallingUid", String.valueOf(Binder.getCallingUid()));
        } catch (Throwable t) {
            map.put("uid.error", String.valueOf(t));
        }
        try {
            String helper = FakeSuInstaller.getHelperScriptPath();
            File helperFile = new File(helper);
            File binDir = new File(helperFile.getParentFile(), "bin");
            map.put("helperPath", helper);
            map.put("helperExists", String.valueOf(helperFile.isFile()));
            map.put("helperSize", String.valueOf(helperFile.length()));
            map.put("helperExecutable", String.valueOf(helperFile.canExecute()));
            map.put("binDir", binDir.getAbsolutePath());
            map.put("binDirExists", String.valueOf(binDir.isDirectory()));
        } catch (Throwable t) {
            map.put("helper.error", String.valueOf(t));
        }
        try {
            map.put("build.TAGS", String.valueOf(Build.TAGS));
            map.put("build.TYPE", String.valueOf(Build.TYPE));
            map.put("build.MODEL", String.valueOf(Build.MODEL));
            map.put("prop.ro.debuggable", getSystemProperty("ro.debuggable"));
            map.put("rootPathsCount", String.valueOf(FakeRootArtifacts.getRootPaths().length));
            map.put("rootPackagesCount", String.valueOf(FakeRootArtifacts.getRootPackages().length));
        } catch (Throwable t) {
            map.put("env.error", String.valueOf(t));
        }
        return map;
    }

    public static JSONObject snapshotJson() {
        JSONObject o = new JSONObject();
        try {
            for (Map.Entry<String, String> entry : snapshot().entrySet()) {
                o.put(entry.getKey(), entry.getValue());
            }
        } catch (Throwable ignored) {
        }
        return o;
    }

    /**
     * Runs the full in-process self-test. The expectations depend on whether fake root is enabled
     * for this process: when enabled, every spoofed value must be visible; when disabled, the
     * process must behave like a normal unprivileged app (no uid 0, no fake su).
     */
    public static List<Check> selfTest() {
        List<Check> checks = new ArrayList<>();
        boolean enabled = FakeRootManager.isEnabled();
        boolean applied = FakeRootManager.isApplied();

        info(checks, "fake_root.enabled", String.valueOf(enabled));
        check(checks, "guest.process", "true", String.valueOf(isGuestProcess()), isGuestProcess());
        check(checks, "fake_root.applied", "true", String.valueOf(applied), applied);

        // ---- Identity: Java layer -------------------------------------------------------
        int myUid = -1;
        try {
            myUid = Process.myUid();
        } catch (Throwable ignored) {
        }
        expectFakeUid(checks, "process.myUid", enabled, myUid);
        try {
            expectFakeUid(checks, "os.getuid", enabled, Os.getuid());
            expectFakeUid(checks, "os.geteuid", enabled, Os.geteuid());
            expectFakeUid(checks, "os.getgid", enabled, Os.getgid());
            expectFakeUid(checks, "os.getegid", enabled, Os.getegid());
        } catch (Throwable t) {
            check(checks, "os.identity", "no exception", String.valueOf(t), false);
        }
        try {
            expectFakeUid(checks, "binder.getCallingUid", enabled, Binder.getCallingUid());
        } catch (Throwable t) {
            check(checks, "binder.getCallingUid", "no exception", String.valueOf(t), false);
        }

        // ---- Identity: native libc layer -------------------------------------------------
        Map<String, String> nativeDiag = parseNativeDiagnostics();
        String hooksOkText = nativeDiag.get("libc_hooks_ok");
        int hooksOk = parseInt(hooksOkText, 0);
        check(checks, "native.libc_hooks_ok", ">= 8", String.valueOf(hooksOk), hooksOk >= 8);
        expectNativeProbeUid(checks, nativeDiag, "probe.getuid", enabled);
        expectNativeProbeUid(checks, nativeDiag, "probe.geteuid", enabled);
        expectNativeProbeUid(checks, nativeDiag, "probe.getgid", enabled);
        expectNativeProbeUid(checks, nativeDiag, "probe.getegid", enabled);

        String accessSu = nativeDiag.get("probe.access_su");
        boolean accessSuOk = enabled ? "0".equals(accessSu) : !"0".equals(accessSu);
        check(checks, "native.access(/system/xbin/su)", enabled ? "0" : "!= 0",
                String.valueOf(accessSu), accessSuOk);

        String statSu = nativeDiag.get("probe.stat_su");
        boolean statSuOk = enabled ? "0".equals(statSu) : !"0".equals(statSu);
        check(checks, "native.stat(/system/xbin/su)", enabled ? "0" : "!= 0",
                String.valueOf(statSu), statSuOk);
        if (enabled && "0".equals(statSu)) {
            check(checks, "native.stat.su.uid", "0",
                    String.valueOf(nativeDiag.get("probe.stat_su.uid")),
                    "0".equals(nativeDiag.get("probe.stat_su.uid")));
            check(checks, "native.stat.su.isexec", "1",
                    String.valueOf(nativeDiag.get("probe.stat_su.isexec")),
                    "1".equals(nativeDiag.get("probe.stat_su.isexec")));
        }

        String statModules = nativeDiag.get("probe.stat_modules");
        boolean statModulesOk = enabled
                ? ("0".equals(statModules) && "1".equals(nativeDiag.get("probe.stat_modules.isdir")))
                : !"0".equals(statModules);
        check(checks, "native.stat(/data/adb/modules) is dir", enabled ? "0 + isdir=1" : "!= 0",
                statModules + (enabled ? " isdir=" + nativeDiag.get("probe.stat_modules.isdir") : ""),
                statModulesOk);

        // ---- Fake root helper installation ----------------------------------------------
        String helperPath = "";
        try {
            helperPath = FakeSuInstaller.getHelperScriptPath();
        } catch (Throwable ignored) {
        }
        File helperFile = new File(helperPath);
        File binDir = new File(helperFile.getParentFile(), "bin");
        File suWrapper = new File(binDir, "su");
        File idWrapper = new File(binDir, "id");
        expectTrueWhenEnabled(checks, "helper.exists", enabled, helperFile.isFile());
        expectTrueWhenEnabled(checks, "helper.executable", enabled, helperFile.canExecute());
        expectTrueWhenEnabled(checks, "helper.wrapper_su", enabled,
                suWrapper.isFile() && suWrapper.canExecute());
        expectTrueWhenEnabled(checks, "helper.wrapper_id", enabled,
                idWrapper.isFile() && idWrapper.canExecute());

        // ---- Root artifacts via java.io.File --------------------------------------------
        File suFile = new File("/system/xbin/su");
        expectArtifactVisibility(checks, "file.su.exists", enabled,
                String.valueOf(suFile.exists()));
        expectArtifactVisibility(checks, "file.su.canExecute", enabled,
                String.valueOf(suFile.canExecute()));
        File modulesDir = new File("/data/adb/modules");
        expectArtifactVisibility(checks, "file.modules.exists", enabled,
                String.valueOf(modulesDir.exists()));
        expectArtifactVisibility(checks, "file.modules.isDirectory", enabled,
                String.valueOf(modulesDir.isDirectory()));
        File shFile = new File("/system/bin/sh");
        check(checks, "file.sh.exists", "true", String.valueOf(shFile.exists()), shFile.exists());
        File absentFile = new File("/system/bin/vr_not_a_real_file");
        check(checks, "file.absent_stays_absent", "false", String.valueOf(absentFile.exists()),
                !absentFile.exists());

        // ---- Properties and Build fields -------------------------------------------------
        String debugProp = getSystemProperty("ro.debuggable");
        check(checks, "prop.ro.debuggable", enabled ? "1" : "!= 1", debugProp,
                enabled ? "1".equals(debugProp) : !"1".equals(debugProp));
        String tags = String.valueOf(Build.TAGS);
        check(checks, "build.TAGS", enabled ? "test-keys" : "!= test-keys", tags,
                enabled ? "test-keys".equals(tags) : !"test-keys".equals(tags));
        String type = String.valueOf(Build.TYPE);
        check(checks, "build.TYPE", enabled ? "userdebug" : "!= userdebug", type,
                enabled ? "userdebug".equals(type) : !"userdebug".equals(type));

        // ---- Fake su / exec rewriting ----------------------------------------------------
        String idOut = exec("id");
        check(checks, "exec.id", enabled ? "uid=0..." : "not uid=0", firstLine(idOut),
                enabled ? idOut.startsWith("uid=0") : !idOut.startsWith("uid=0"));

        String whoamiOut = exec("whoami");
        check(checks, "exec.whoami", enabled ? "root" : "!= root", firstLine(whoamiOut),
                enabled ? "root".equals(whoamiOut.trim()) : !"root".equals(whoamiOut.trim()));

        String whichSuOut = exec("which", "su");
        check(checks, "exec.which_su", enabled ? "/system/xbin/su" : "!= /system/xbin/su",
                firstLine(whichSuOut),
                enabled ? "/system/xbin/su".equals(whichSuOut.trim())
                        : !"/system/xbin/su".equals(whichSuOut.trim()));

        String suIdOut = exec("su", "-c", "id");
        check(checks, "exec.su_-c_id", enabled ? "uid=0..." : "not uid=0", firstLine(suIdOut),
                enabled ? suIdOut.startsWith("uid=0") : !suIdOut.startsWith("uid=0"));

        String suWhoamiOut = exec("su", "-c", "whoami");
        check(checks, "exec.su_-c_whoami", enabled ? "root" : "!= root", firstLine(suWhoamiOut),
                enabled ? "root".equals(suWhoamiOut.trim()) : !"root".equals(suWhoamiOut.trim()));

        String shIdOut = exec("/system/bin/sh", "-c", "id");
        check(checks, "exec.sh_-c_id (PATH wrapper)", enabled ? "uid=0..." : "not uid=0",
                firstLine(shIdOut),
                enabled ? shIdOut.startsWith("uid=0") : !shIdOut.startsWith("uid=0"));

        String getpropOut = exec("getprop", "ro.debuggable");
        check(checks, "exec.getprop_ro.debuggable", enabled ? "1" : "!= 1", firstLine(getpropOut),
                enabled ? "1".equals(getpropOut.trim()) : !"1".equals(getpropOut.trim()));

        String suVersionOut = exec("su", "--version");
        info(checks, "exec.su_--version", firstLine(suVersionOut));

        // ---- Synthetic root manager packages ---------------------------------------------
        Context context = getAppContext();
        boolean magiskVisible = false;
        int magiskUid = -1;
        if (context != null) {
            try {
                PackageInfo info = context.getPackageManager().getPackageInfo(MAGISK_PACKAGE, 0);
                magiskVisible = info != null;
                if (info != null && info.applicationInfo != null) {
                    magiskUid = info.applicationInfo.uid;
                }
            } catch (Throwable ignored) {
            }
        }
        check(checks, "package.magisk.visible", enabled ? "true" : "false",
                String.valueOf(magiskVisible), enabled == magiskVisible);
        if (magiskVisible) {
            info(checks, "package.magisk.uid", String.valueOf(magiskUid));
        }

        // ---- Spoofed permission checks ---------------------------------------------------
        int writeSecure = -999;
        int installPackages = -999;
        if (context != null) {
            try {
                writeSecure = context.checkPermission(Manifest.permission.WRITE_SECURE_SETTINGS,
                        Process.myPid(), Process.myUid());
            } catch (Throwable ignored) {
            }
            try {
                installPackages = context.checkCallingOrSelfPermission(
                        Manifest.permission.INSTALL_PACKAGES);
            } catch (Throwable ignored) {
            }
        }
        check(checks, "permission.WRITE_SECURE_SETTINGS", enabled ? "GRANTED" : "any",
                permissionName(writeSecure),
                enabled ? writeSecure == PackageManager.PERMISSION_GRANTED : true);
        check(checks, "permission.INSTALL_PACKAGES", enabled ? "GRANTED" : "any",
                permissionName(installPackages),
                enabled ? installPackages == PackageManager.PERMISSION_GRANTED : true);

        return checks;
    }

    public static JSONArray selfTestJson() {
        JSONArray array = new JSONArray();
        try {
            for (Check check : selfTest()) {
                array.put(check.toJson());
            }
        } catch (Throwable ignored) {
        }
        return array;
    }

    /**
     * Human readable multi-line self-test report.
     */
    public static String selfTestReport() {
        StringBuilder sb = new StringBuilder();
        try {
            List<Check> checks = selfTest();
            int passed = 0;
            int failed = 0;
            for (Check check : checks) {
                sb.append(check).append('\n');
                if (!check.informational) {
                    if (check.pass) {
                        passed++;
                    } else {
                        failed++;
                    }
                }
            }
            sb.append("summary: passed=").append(passed).append(" failed=").append(failed);
        } catch (Throwable t) {
            sb.append("error: ").append(t);
        }
        return sb.toString();
    }

    /**
     * Full machine readable response for the host Debug Root Console. Includes the snapshot,
     * native diagnostics and self-test checks.
     */
    public static JSONObject buildResponse(String nonce) {
        JSONObject response = new JSONObject();
        try {
            response.put("nonce", nonce);
            response.put("kind", "response");
            response.put("protocol", PROTOCOL_VERSION);
            response.put("timestamp", System.currentTimeMillis());
            response.put("pid", Process.myPid());
            response.put("sdkInt", Build.VERSION.SDK_INT);
            response.put("fakeRootEnabled", FakeRootManager.isEnabled());
            response.put("fakeRootApplied", FakeRootManager.isApplied());
            try {
                response.put("guestPackage", String.valueOf(BActivityThread.getAppPackageName()));
                response.put("guestProcess", String.valueOf(BActivityThread.getAppProcessName()));
                response.put("userId", BActivityThread.getUserId());
            } catch (Throwable t) {
                response.put("guestPackage", "");
                response.put("guestProcess", "");
                response.put("userId", -1);
            }
            response.put("processName", String.valueOf(getProcessNameFallback()));
            response.put("native", nativeDiagnostics());
            response.put("snapshot", snapshotJson());

            JSONArray array = new JSONArray();
            int passed = 0;
            int failed = 0;
            for (Check check : selfTest()) {
                array.put(check.toJson());
                if (!check.informational) {
                    if (check.pass) {
                        passed++;
                    } else {
                        failed++;
                    }
                }
            }
            response.put("checks", array);
            response.put("passed", passed);
            response.put("failed", failed);
        } catch (Throwable t) {
            try {
                response.put("error", String.valueOf(t));
            } catch (Throwable ignored) {
            }
        }
        return response;
    }

    // ---------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------

    private static void check(List<Check> checks, String name, String expected, String actual,
                              boolean pass) {
        checks.add(new Check(name, expected, actual, pass, false));
    }

    private static void info(List<Check> checks, String name, String actual) {
        checks.add(new Check(name, "", actual, true, true));
    }

    private static void expectFakeUid(List<Check> checks, String name, boolean enabled, int uid) {
        if (enabled) {
            check(checks, name, "0", String.valueOf(uid), uid == 0);
        } else {
            check(checks, name, "!= 0", String.valueOf(uid), uid != 0);
        }
    }

    private static void expectNativeProbeUid(List<Check> checks, Map<String, String> diag,
                                             String key, boolean enabled) {
        String value = diag.get(key);
        boolean ok = enabled ? "0".equals(value) : (value != null && !"0".equals(value));
        check(checks, "native." + key, enabled ? "0" : "!= 0", String.valueOf(value), ok);
    }

    private static void expectTrueWhenEnabled(List<Check> checks, String name, boolean enabled,
                                              boolean actual) {
        if (enabled) {
            check(checks, name, "true", String.valueOf(actual), actual);
        } else {
            info(checks, name, String.valueOf(actual));
        }
    }

    /**
     * Root artifacts must look present when fake root is enabled and absent when it is disabled
     * (target devices are unrooted stock phones).
     */
    private static void expectArtifactVisibility(List<Check> checks, String name, boolean enabled,
                                                 String actual) {
        String expected = String.valueOf(enabled);
        check(checks, name, expected, actual, expected.equals(actual));
    }

    private static String permissionName(int value) {
        if (value == PackageManager.PERMISSION_GRANTED) {
            return "GRANTED";
        }
        if (value == PackageManager.PERMISSION_DENIED) {
            return "DENIED";
        }
        return String.valueOf(value);
    }

    private static int parseInt(String text, int fallback) {
        if (text == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(text.trim());
        } catch (Throwable t) {
            return fallback;
        }
    }

    private static String firstLine(String text) {
        if (text == null) {
            return "";
        }
        int nl = text.indexOf('\n');
        String line = nl >= 0 ? text.substring(0, nl) : text;
        if (line.length() > 200) {
            line = line.substring(0, 200) + "...";
        }
        return line.trim();
    }

    private static Context getAppContext() {
        try {
            android.app.Application application = BlackBoxCore.getApplication();
            if (application != null) {
                return application;
            }
        } catch (Throwable ignored) {
        }
        try {
            return BlackBoxCore.getContext();
        } catch (Throwable t) {
            return null;
        }
    }

    private static String getProcessNameFallback() {
        try {
            String name = BActivityThread.getAppProcessName();
            if (name != null) {
                return name;
            }
        } catch (Throwable ignored) {
        }
        try {
            String processName = BlackBoxCore.getAppProcessName();
            if (processName != null) {
                return processName;
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static String getSystemProperty(String key) {
        try {
            Class<?> clazz = Class.forName("android.os.SystemProperties");
            Method get = clazz.getMethod("get", String.class, String.class);
            Object value = get.invoke(null, key, "");
            return value == null ? "" : String.valueOf(value);
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * Runs a command through ProcessBuilder (which goes through the native forkAndExec hook) and
     * returns its merged stdout/stderr, trimmed. Never throws.
     */
    private static String exec(String... command) {
        java.lang.Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(true);
            process = builder.start();
            try {
                process.getOutputStream().close();
            } catch (Throwable ignored) {
            }
            final InputStream in = process.getInputStream();
            final StringBuilder out = new StringBuilder();
            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    byte[] buffer = new byte[1024];
                    try {
                        int read;
                        while ((read = in.read(buffer)) > 0) {
                            if (out.length() < EXEC_OUTPUT_LIMIT) {
                                out.append(new String(buffer, 0, read, StandardCharsets.UTF_8));
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }, "vr-debug-exec-reader");
            reader.setDaemon(true);
            reader.start();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                process.waitFor(EXEC_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } else {
                process.waitFor();
            }
            reader.join(500L);
            return out.toString().trim();
        } catch (Throwable t) {
            return "error: " + t;
        } finally {
            if (process != null) {
                try {
                    process.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
