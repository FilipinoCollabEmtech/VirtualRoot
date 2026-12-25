package top.niunaijun.blackbox.fake.debug;

import android.os.FileObserver;
import android.os.Process;

import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.utils.Slog;

/**
 * Guest-side agent that answers diagnostics requests from the host Debug Root Console.
 *
 * <p>Started once per guest process from {@code FakeRootManager.applyToCurrentProcess}. Runs a
 * daemon thread that watches the mailbox directory with {@link FileObserver} and also polls every
 * few seconds as a fallback (some kernels/OEM ROMs drop inotify events on app-private dirs).
 * Requests are matched by target PID, or by package/user id when {@code targetPid <= 0}.</p>
 *
 * <p>Requests are answered on short-lived worker threads so that a slow fake-{@code su} probe
 * never blocks the watcher loop.</p>
 */
public final class VirtualRootDebugAgent {
    private static final String TAG = "VRDebugAgent";

    private static final long POLL_INTERVAL_MS = 2000L;
    private static final long INITIAL_RETRY_MS = 500L;
    private static final int INITIAL_RETRIES = 20;
    private static final int HANDLED_CAPACITY = 256;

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

        final File watchDir = dir;
        FileObserver observer = null;
        try {
            observer = new FileObserver(watchDir.getAbsolutePath(),
                    FileObserver.CREATE | FileObserver.MOVED_TO | FileObserver.CLOSE_WRITE) {
                @Override
                public void onEvent(int event, String path) {
                    if (event == FileObserver.OVERFLOW || path == null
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
            Thread worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    answer(dir, request);
                }
            }, "vr-debug-answer");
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
                response.put("fakeRootEnabled", VirtualRootDebug.isFakeRootEnabled());
                response.put("fakeRootApplied", VirtualRootDebug.isFakeRootApplied());
            } else {
                response = VirtualRootDebug.buildResponse(nonce);
            }
            File out = new File(dir,
                    VirtualRootDebugMailbox.responseName(nonce, Process.myPid()));
            boolean ok = VirtualRootDebugMailbox.writeAtomic(out,
                    response.toString().getBytes(StandardCharsets.UTF_8));
            Slog.d(TAG, "Answered " + action + " nonce=" + nonce + " pid=" + Process.myPid()
                    + " ok=" + ok + " passed=" + response.optInt("passed", -1)
                    + " failed=" + response.optInt("failed", -1));
        } catch (Throwable t) {
            Slog.w(TAG, "Unable to answer request " + nonce, t);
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
