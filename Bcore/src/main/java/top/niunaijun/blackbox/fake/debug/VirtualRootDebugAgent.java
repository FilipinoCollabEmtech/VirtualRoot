package top.niunaijun.blackbox.fake.debug;

import android.os.FileObserver;
import android.os.Process;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.utils.Slog;

/**
 * Guest-side agent that runs inside every guest process started by VirtualRoot.
 *
 * <p>Two jobs:</p>
 * <ul>
 *   <li><b>Heartbeat:</b> publishes {@code <host files>/vr-debug/guests/<pid>.json} once per
 *       second so the host control API can map host PIDs to guest packages, process names and
 *       users.</li>
 *   <li><b>Request mailbox:</b> watches {@code <host files>/vr-debug/requests/} with a
 *       {@link FileObserver} and also polls as a fallback; answers actions such as
 *       {@code diagnose}, {@code ping}, {@code guest_info} and the {@code mem_*} family
 *       (implemented in {@link VirtualRootMemory}).</li>
 * </ul>
 *
 * <p>Requests are matched by target PID, or by package/user id when {@code targetPid <= 0}.
 * Requests are answered on short-lived worker threads so a slow memory scan never blocks the
 * watcher loop.</p>
 */
public final class VirtualRootDebugAgent {
    private static final String TAG = "VRDebugAgent";

    private static final long POLL_INTERVAL_MS = 750L;
    private static final long HEARTBEAT_INTERVAL_MS = 1000L;
    private static final long INITIAL_RETRY_MS = 500L;
    private static final int INITIAL_RETRIES = 20;
    private static final int HANDLED_CAPACITY = 512;

    private static final AtomicBoolean sStarted = new AtomicBoolean(false);

    private static final Object HANDLED_LOCK = new Object();
    private static final Map<String, Boolean> sHandled =
            new LinkedHashMap<String, Boolean>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > HANDLED_CAPACITY;
                }
            };

    private VirtualRootDebugAgent() {
    }

    public static void startIfNeeded() {
        if (!sStarted.compareAndSet(false, true)) {
            return;
        }
        try {
            Thread thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    runLoop();
                }
            }, "vr-debug-agent");
            thread.setDaemon(true);
            thread.start();
        } catch (Throwable t) {
            sStarted.set(false);
            Slog.w(TAG, "Unable to start debug agent thread", t);
        }
    }

    public static boolean isStarted() {
        return sStarted.get();
    }

    private static void runLoop() {
        File dir = VirtualRootDebugMailbox.ensureMailboxDir();
        for (int i = 0; dir == null && i < INITIAL_RETRIES; i++) {
            sleepQuietly(INITIAL_RETRY_MS);
            dir = VirtualRootDebugMailbox.ensureMailboxDir();
        }
        if (dir == null) {
            Slog.w(TAG, "Mailbox directory unavailable; debug agent disabled for pid "
                    + Process.myPid());
            return;
        }

        startHeartbeat();

        final File watchDir = dir;
        FileObserver observer = null;
        try {
            observer = new FileObserver(watchDir.getAbsolutePath(),
                    FileObserver.CREATE | FileObserver.MOVED_TO | FileObserver.CLOSE_WRITE) {
                @Override
                public void onEvent(int event, String path) {
                    if (path == null
                            || path.endsWith(VirtualRootDebugMailbox.REQUEST_SUFFIX)) {
                        try {
                            scan(watchDir);
                        } catch (Throwable t) {
                            Slog.w(TAG, "scan failed", t);
                        }
                    }
                }
            };
            observer.startWatching();
        } catch (Throwable t) {
            Slog.w(TAG, "FileObserver unavailable, falling back to polling", t);
            observer = null;
        }

        Slog.d(TAG, "Debug agent started pid=" + Process.myPid() + " dir=" + watchDir);
        try {
            scan(watchDir);
        } catch (Throwable t) {
            Slog.w(TAG, "initial scan failed", t);
        }

        while (true) {
            sleepQuietly(POLL_INTERVAL_MS);
            try {
                scan(watchDir);
            } catch (Throwable t) {
                Slog.w(TAG, "poll scan failed", t);
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Heartbeat
    // ---------------------------------------------------------------------------------------

    private static final AtomicBoolean sHeartbeatStarted = new AtomicBoolean(false);

    private static void startHeartbeat() {
        if (!sHeartbeatStarted.compareAndSet(false, true)) {
            return;
        }
        try {
            Thread thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    while (true) {
                        try {
                            writeHeartbeat();
                        } catch (Throwable t) {
                            // Heartbeats must never crash the guest process.
                        }
                        sleepQuietly(HEARTBEAT_INTERVAL_MS);
                    }
                }
            }, "vr-debug-heartbeat");
            thread.setDaemon(true);
            thread.start();
        } catch (Throwable t) {
            Slog.w(TAG, "Unable to start heartbeat thread", t);
        }
    }

    private static void writeHeartbeat() {
        File dir = VirtualRootDebugMailbox.getGuestsDir();
        if (dir == null) {
            return;
        }
        int pid = Process.myPid();
        JSONObject hb = new JSONObject();
        long now = System.currentTimeMillis();
        try {
            int bpid = -1;
            int buid = -1;
            try {
                bpid = BActivityThread.getAppPid();
            } catch (Throwable ignored) {
            }
            try {
                buid = BActivityThread.getBUid();
            } catch (Throwable ignored) {
            }
            hb.put("pid", pid);
            hb.put("bpid", bpid);
            hb.put("buid", buid);
            hb.put("guestPackage", currentPackage());
            hb.put("guestProcess", currentProcessName());
            hb.put("userId", currentUserId());
            hb.put("uid", Process.myUid());
            hb.put("cmdline", readCmdline(pid));
            hb.put("startedAt", sStartedAt);
            hb.put("updatedAt", now);
            File target = new File(dir, pid + ".json");
            VirtualRootDebugMailbox.writeAtomic(target,
                    hb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
    }

    private static final long sStartedAt = System.currentTimeMillis();

    private static String readCmdline(int pid) {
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

    // ---------------------------------------------------------------------------------------
    // Request handling
    // ---------------------------------------------------------------------------------------

    /**
     * Scans the mailbox directory once and dispatches any new request that targets this process.
     */
    static void scan(File dir) {
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File file : files) {
            if (file == null || !file.isFile()) {
                continue;
            }
            String name = file.getName();
            if (name.startsWith(".") || !name.endsWith(VirtualRootDebugMailbox.REQUEST_SUFFIX)) {
                continue;
            }
            String base = name.substring(0, name.length() - VirtualRootDebugMailbox.REQUEST_SUFFIX.length());
            // Response files are "<nonce>.<pid>.json"; requests are "<nonce>.json".
            if (base.indexOf('.') >= 0) {
                continue;
            }
            if (isHandled(base)) {
                continue;
            }
            String text = VirtualRootDebugMailbox.readText(file);
            if (text == null || text.isEmpty()) {
                continue;
            }
            JSONObject request;
            try {
                request = new JSONObject(text);
            } catch (Throwable t) {
                markHandled(base);
                continue;
            }
            if (!base.equals(request.optString("nonce", ""))) {
                continue;
            }
            String kind = request.optString("kind", "request");
            if (!"request".equals(kind)) {
                markHandled(base);
                continue;
            }
            long createdAt = request.optLong("createdAt", 0L);
            long now = System.currentTimeMillis();
            if (createdAt > 0L && now - createdAt > VirtualRootDebugMailbox.REQUEST_TTL_MS) {
                markHandled(base);
                continue;
            }
            if (!matches(request)) {
                continue;
            }
            markHandled(base);
            dispatch(dir, request);
        }
    }

    private static boolean matches(JSONObject request) {
        int myPid = Process.myPid();
        int targetPid = request.optInt("targetPid", -1);
        if (targetPid == myPid) {
            return true;
        }
        if (targetPid > 0) {
            return false;
        }
        String targetPackage = request.optString("targetPackage", "");
        int userId = request.optInt("userId", -1);
        if (!targetPackage.isEmpty() && !targetPackage.equals(currentPackage())) {
            return false;
        }
        if (userId >= 0 && userId != currentUserId()) {
            return false;
        }
        return true;
    }

    private static void dispatch(final File dir, final JSONObject request) {
        try {
            String action = request.optString("action", "");
            String threadName = action.startsWith("mem_") ? "vr-mem-" + action
                    : (action.startsWith("hook_") ? "vr-hook-" + action : "vr-debug-answer");
            Thread worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    answer(dir, request);
                }
            }, threadName);
            worker.setDaemon(true);
            worker.start();
        } catch (Throwable t) {
            Slog.w(TAG, "Unable to spawn answer thread", t);
        }
    }

    private static void answer(File dir, JSONObject request) {
        String nonce = request.optString("nonce", "");
        String action = request.optString("action", VirtualRootDebugMailbox.ACTION_DIAGNOSE);
        if (nonce.isEmpty()) {
            return;
        }
        JSONObject params = request.optJSONObject("params");
        try {
            JSONObject response;
            if (VirtualRootDebugMailbox.ACTION_PING.equals(action)) {
                response = new JSONObject();
                response.put("nonce", nonce);
                response.put("kind", "pong");
                response.put("protocol", VirtualRootDebug.PROTOCOL_VERSION);
                response.put("pid", Process.myPid());
                response.put("timestamp", System.currentTimeMillis());
                response.put("guestPackage", currentPackage());
                response.put("guestProcess", currentProcessName());
                response.put("userId", currentUserId());
            } else if (action != null && action.startsWith("mem_")) {
                response = VirtualRootMemory.handle(action, params);
                response.put("nonce", nonce);
                response.put("kind", "response");
                response.put("protocol", VirtualRootDebug.PROTOCOL_VERSION);
                response.put("timestamp", System.currentTimeMillis());
                response.put("guestPackage", currentPackage());
                response.put("guestProcess", currentProcessName());
                response.put("userId", currentUserId());
            } else if (action != null && action.startsWith("hook_")) {
                response = VirtualRootHooks.handle(action, params);
                response.put("nonce", nonce);
                response.put("kind", "response");
                response.put("protocol", VirtualRootDebug.PROTOCOL_VERSION);
                response.put("timestamp", System.currentTimeMillis());
                response.put("guestPackage", currentPackage());
                response.put("guestProcess", currentProcessName());
                response.put("userId", currentUserId());
            } else {
                // diagnose / guest_info / anything unknown: return the full guest snapshot.
                response = VirtualRootDebug.buildResponse(nonce);
            }
            File out = new File(dir,
                    VirtualRootDebugMailbox.responseName(nonce, Process.myPid()));
            boolean ok = VirtualRootDebugMailbox.writeAtomic(out,
                    response.toString().getBytes(StandardCharsets.UTF_8));
            Slog.d(TAG, "Answered " + action + " nonce=" + nonce + " pid=" + Process.myPid()
                    + " ok=" + ok + (response.has("error") ? " error=" + response.optString("error") : ""));
        } catch (Throwable t) {
            Slog.w(TAG, "Unable to answer request " + nonce, t);
            try {
                JSONObject err = new JSONObject();
                err.put("nonce", nonce);
                err.put("kind", "response");
                err.put("error", t.getClass().getSimpleName() + ": " + t.getMessage());
                err.put("pid", Process.myPid());
                File out = new File(dir,
                        VirtualRootDebugMailbox.responseName(nonce, Process.myPid()));
                VirtualRootDebugMailbox.writeAtomic(out,
                        err.toString().getBytes(StandardCharsets.UTF_8));
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean isHandled(String nonce) {
        synchronized (HANDLED_LOCK) {
            return sHandled.containsKey(nonce);
        }
    }

    private static void markHandled(String nonce) {
        synchronized (HANDLED_LOCK) {
            sHandled.put(nonce, Boolean.TRUE);
        }
    }

    static String currentPackage() {
        try {
            String name = BActivityThread.getAppPackageName();
            if (name != null) {
                return name;
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    static String currentProcessName() {
        try {
            String name = BActivityThread.getAppProcessName();
            if (name != null) {
                return name;
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    static int currentUserId() {
        try {
            return BActivityThread.getUserId();
        } catch (Throwable t) {
            return -1;
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
