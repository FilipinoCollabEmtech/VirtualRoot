package top.niunaijun.blackbox.fake.debug;

import android.content.Context;
import android.os.Build;
import android.os.Process;

import org.json.JSONObject;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.core.env.BEnvironment;

/**
 * In-process introspection helpers used by {@link VirtualRootDebugAgent} to describe the guest
 * process it runs in (no spoofing: the guest sees the real host uid, no fake su or fake root
 * artifacts).
 */
public final class VirtualRootDebug {
    public static final int PROTOCOL_VERSION = 2;

    private VirtualRootDebug() {
    }

    public static boolean isGuestProcess() {
        try {
            return BActivityThread.isThreadInit() && BActivityThread.currentActivityThread().isInit();
        } catch (Throwable t) {
            return false;
        }
    }

    public static Map<String, String> snapshot() {
        Map<String, String> map = new LinkedHashMap<>();
        try {
            map.put("guestProcess", String.valueOf(isGuestProcess()));
            map.put("pid", String.valueOf(Process.myPid()));
            map.put("sdkInt", String.valueOf(Build.VERSION.SDK_INT));
            map.put("process.myUid", String.valueOf(Process.myUid()));
            map.put("appPackage", String.valueOf(safePackage()));
            map.put("appProcess", String.valueOf(safeProcessName()));
            map.put("userId", String.valueOf(safeUserId()));
            map.put("bpid", String.valueOf(safeBpid()));
            map.put("buid", String.valueOf(safeBUid()));
            map.put("hostPackage", String.valueOf(safeHostPkg()));
            map.put("hostUid", String.valueOf(safeHostUid()));
        } catch (Throwable t) {
            map.put("error", String.valueOf(t));
        }
        try {
            String pkg = safePackage();
            if (pkg != null && !pkg.isEmpty()) {
                map.put("dataRoot", BEnvironment.getDataDir(pkg, safeUserId()).getAbsolutePath());
                map.put("externalDataRoot", BEnvironment.getExternalDataDir(pkg, safeUserId()).getAbsolutePath());
            }
        } catch (Throwable t) {
            map.put("paths.error", String.valueOf(t));
        }
        return map;
    }

    public static JSONObject buildResponse(String nonce) {
        JSONObject response = new JSONObject();
        try {
            response.put("nonce", nonce);
            response.put("kind", "response");
            response.put("protocol", PROTOCOL_VERSION);
            response.put("timestamp", System.currentTimeMillis());
            response.put("pid", Process.myPid());
            response.put("sdkInt", Build.VERSION.SDK_INT);
            response.put("guestPackage", safePackage());
            response.put("guestProcess", safeProcessName());
            response.put("userId", safeUserId());
            response.put("bpid", safeBpid());
            response.put("buid", safeBUid());
            response.put("uid", Process.myUid());
            response.put("processName", String.valueOf(guestProcessNameFallback()));
            response.put("cmdline", VirtualRootGuestsCompat.cmdline(Process.myPid()));
            try {
                response.put("dataRoot", BEnvironment.getDataDir(safePackage(), safeUserId()).getAbsolutePath());
                response.put("externalDataRoot",
                        BEnvironment.getExternalDataDir(safePackage(), safeUserId()).getAbsolutePath());
            } catch (Throwable ignored) {
            }
            JSONObject snap = new JSONObject();
            for (Map.Entry<String, String> e : snapshot().entrySet()) {
                try {
                    snap.put(e.getKey(), e.getValue());
                } catch (Throwable ignored) {
                }
            }
            response.put("snapshot", snap);
        } catch (Throwable t) {
            try {
                response.put("error", String.valueOf(t));
            } catch (Throwable ignored) {
            }
        }
        return response;
    }

    private static String safePackage() {
        try {
            String s = BActivityThread.getAppPackageName();
            return s == null ? "" : s;
        } catch (Throwable t) {
            return "";
        }
    }

    private static String safeProcessName() {
        try {
            String s = BActivityThread.getAppProcessName();
            return s == null ? "" : s;
        } catch (Throwable t) {
            return "";
        }
    }

    private static int safeUserId() {
        try {
            return BActivityThread.getUserId();
        } catch (Throwable t) {
            return 0;
        }
    }

    private static int safeBpid() {
        try {
            return BActivityThread.getAppPid();
        } catch (Throwable t) {
            return -1;
        }
    }

    private static int safeBUid() {
        try {
            return BActivityThread.getBUid();
        } catch (Throwable t) {
            return -1;
        }
    }

    private static String safeHostPkg() {
        try {
            return BlackBoxCore.getHostPkg();
        } catch (Throwable t) {
            return "";
        }
    }

    private static int safeHostUid() {
        try {
            return BlackBoxCore.getHostUid();
        } catch (Throwable t) {
            return -1;
        }
    }

    private static String guestProcessNameFallback() {
        try {
            String name = BActivityThread.getAppProcessName();
            if (name != null) {
                return name;
            }
        } catch (Throwable ignored) {
        }
        try {
            String name = BlackBoxCore.getAppProcessName();
            if (name != null) {
                return name;
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static File safeFilesDir() {
        try {
            Context context = BlackBoxCore.getContext();
            return context == null ? null : context.getFilesDir();
        } catch (Throwable t) {
            return null;
        }
    }

    /** Tiny internal helper to avoid a dependency cycle with the host control package. */
    static final class VirtualRootGuestsCompat {
        static String cmdline(int pid) {
            java.io.FileInputStream in = null;
            try {
                in = new java.io.FileInputStream("/proc/" + pid + "/cmdline");
                byte[] buf = new byte[512];
                int n = in.read(buf);
                if (n <= 0) {
                    return "";
                }
                String s = new String(buf, 0, n, java.nio.charset.StandardCharsets.UTF_8);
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
    }
}
