package top.niunaijun.blackbox.fake.debug;

import android.app.ActivityManager;
import android.content.Context;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.utils.Slog;

/**
 * File based request/response mailbox shared by the host UI process and guest processes.
 *
 * <p>Guest processes are same-UID siblings of the host process, so a plain directory in the host
 * app's private files dir is reachable by every process without Binder or broadcast plumbing.
 * The host writes a request file {@code <nonce>.json} into
 * {@code <files>/vr-debug/requests/}; every guest process runs a {@link VirtualRootDebugAgent}
 * that watches that directory and answers requests addressed to its PID by writing
 * {@code <nonce>.<pid>.json}.</p>
 *
 * <p>All file writes are performed with a temporary file followed by an atomic rename so readers
 * never observe a partially written document.</p>
 */
public final class VirtualRootDebugMailbox {
    private static final String TAG = "VRDebugMailbox";

    public static final String DIR_NAME = "vr-debug";
    public static final String REQUESTS_DIR_NAME = "requests";
    public static final String REQUEST_SUFFIX = ".json";
    public static final String TMP_SUFFIX = ".tmp";

    public static final String ACTION_DIAGNOSE = "diagnose";
    public static final String ACTION_PING = "ping";

    public static final long REQUEST_TTL_MS = 60000L;
    public static final long STALE_FILE_MS = 120000L;
    public static final long DEFAULT_TIMEOUT_MS = 8000L;

    private VirtualRootDebugMailbox() {
    }

    /**
     * Running guest process as reported by the host ActivityManager. Guest processes are named
     * {@code <hostPackage>:p<bpid>} by {@code BProcessManagerService}.
     */
    public static final class GuestProcess {
        public int pid;
        public int bpid;
        public String processName = "";

        @Override
        public String toString() {
            return processName + " (pid " + pid + ")";
        }
    }

    public static final String GUESTS_DIR_NAME = "guests";

    public static File getMailboxDir() {
        try {
            Context context = BlackBoxCore.getContext();
            if (context == null) {
                return null;
            }
            return new File(new File(context.getFilesDir(), DIR_NAME), REQUESTS_DIR_NAME);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Root of all VirtualRoot state directories: {@code <host files>/vr-debug}. */
    public static File getDebugDir() {
        try {
            Context context = BlackBoxCore.getContext();
            if (context == null) {
                return null;
            }
            File dir = new File(context.getFilesDir(), DIR_NAME);
            if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
                return null;
            }
            return dir;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Directory where guest processes publish their heartbeat files ({@code <pid>.json}). */
    public static File getGuestsDir() {
        File root = getDebugDir();
        if (root == null) {
            return null;
        }
        File dir = new File(root, GUESTS_DIR_NAME);
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            return null;
        }
        return dir;
    }

    public static File ensureMailboxDir() {
        File dir = getMailboxDir();
        if (dir == null) {
            return null;
        }
        try {
            if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
                return null;
            }
        } catch (Throwable t) {
            return null;
        }
        return dir;
    }

    public static String newNonce() {
        return Long.toString(System.currentTimeMillis(), 36)
                + "-" + Integer.toHexString((int) (Math.random() * 0x7fffffff))
                + "-" + android.os.Process.myPid();
    }

    public static JSONObject createRequest(String nonce, int targetPid, String targetPackage,
                                           int userId, String action) {
        return createRequest(nonce, targetPid, targetPackage, userId, action, null);
    }

    public static JSONObject createRequest(String nonce, int targetPid, String targetPackage,
                                           int userId, String action, JSONObject params) {
        JSONObject request = new JSONObject();
        try {
            request.put("nonce", nonce);
            request.put("kind", "request");
            request.put("protocol", VirtualRootDebug.PROTOCOL_VERSION);
            request.put("targetPid", targetPid);
            request.put("targetPackage", targetPackage == null ? "" : targetPackage);
            request.put("userId", userId);
            request.put("action", action == null ? ACTION_DIAGNOSE : action);
            if (params != null) {
                request.put("params", params);
            }
            request.put("createdAt", System.currentTimeMillis());
        } catch (Throwable ignored) {
        }
        return request;
    }

    /**
     * Sends a single action (with optional JSON params) to one guest process and blocks until the
     * response arrives or {@code timeoutMs} elapses. The request/response files are removed
     * before returning. Returns {@code null} on timeout or when the mailbox is unavailable; a
     * guest-side error is returned as a JSON object with an {@code "error"} member.
     */
    public static JSONObject call(int targetPid, String action, JSONObject params, long timeoutMs) {
        File dir = ensureMailboxDir();
        if (dir == null || targetPid <= 0) {
            return null;
        }
        String nonce = newNonce();
        JSONObject request = createRequest(nonce, targetPid, null, -1, action, params);
        if (writeRequest(dir, request) == null) {
            return null;
        }
        JSONObject response = null;
        File responseFile = new File(dir, responseName(nonce, targetPid));
        long deadline = System.currentTimeMillis() + Math.max(100L, timeoutMs);
        while (true) {
            if (responseFile.isFile() && responseFile.length() > 0) {
                String text = readText(responseFile);
                if (text != null && !text.isEmpty()) {
                    try {
                        response = new JSONObject(text);
                        break;
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (System.currentTimeMillis() >= deadline) {
                break;
            }
            sleepQuietly(25L);
        }
        deleteNonce(dir, nonce);
        deleteResponse(dir, nonce, targetPid);
        return response;
    }

    /** Convenience overload with the default timeout. */
    public static JSONObject call(int targetPid, String action, JSONObject params) {
        return call(targetPid, action, params, DEFAULT_TIMEOUT_MS);
    }

    /**
     * Writes {@code <nonce>.json} atomically. Returns the request file or null on failure.
     */
    public static File writeRequest(File dir, JSONObject request) {
        if (dir == null || request == null) {
            return null;
        }
        String nonce = request.optString("nonce", "");
        if (nonce.isEmpty()) {
            return null;
        }
        File target = new File(dir, nonce + REQUEST_SUFFIX);
        if (!writeAtomic(target, request.toString().getBytes(StandardCharsets.UTF_8))) {
            return null;
        }
        return target;
    }

    /**
     * Sends a single request. Returns the nonce or null when the mailbox is unavailable.
     */
    public static String requestDiagnostics(File dir, int targetPid, String targetPackage,
                                            int userId, String action) {
        if (dir == null) {
            return null;
        }
        String nonce = newNonce();
        JSONObject request = createRequest(nonce, targetPid, targetPackage, userId, action);
        return writeRequest(dir, request) == null ? null : nonce;
    }

    /**
     * Blocks until a response for {@code nonce} arrives or {@code timeoutMs} elapses. Returns the
     * parsed responses (normally at most one). Does not delete mailbox files.
     */
    public static List<JSONObject> collectResponses(File dir, String nonce, long timeoutMs) {
        List<JSONObject> responses = new ArrayList<>();
        if (dir == null || nonce == null || nonce.isEmpty()) {
            return responses;
        }
        Map<Integer, Boolean> seen = new HashMap<>();
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMs);
        long lastNew = 0L;
        while (true) {
            boolean found = scanResponses(dir, nonce, responses, seen);
            long now = System.currentTimeMillis();
            if (found) {
                lastNew = now;
            }
            if (now >= deadline) {
                break;
            }
            if (lastNew > 0L && now - lastNew >= 400L) {
                break;
            }
            sleepQuietly(80L);
        }
        return responses;
    }

    /**
     * Sends one diagnostic request per PID and waits up to {@code timeoutMs} for answers.
     * Requests and responses are removed from the mailbox before returning.
     */
    public static List<JSONObject> queryProcesses(File dir, List<Integer> pids, long timeoutMs) {
        List<JSONObject> responses = new ArrayList<>();
        if (dir == null || pids == null || pids.isEmpty()) {
            return responses;
        }
        // Defensive copy: callers may pass a list backed by a mutable collection.
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            return responses;
        }
        cleanupStale(dir, STALE_FILE_MS);

        Map<String, Integer> nonceToPid = new LinkedHashMap<>();
        for (Integer pid : pids) {
            if (pid == null || pid <= 0) {
                continue;
            }
            String nonce = requestDiagnostics(dir, pid, null, -1, ACTION_DIAGNOSE);
            if (nonce != null) {
                nonceToPid.put(nonce, pid);
            }
        }
        if (nonceToPid.isEmpty()) {
            return responses;
        }

        Map<Integer, Boolean> answered = new HashMap<>();
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMs);
        long lastNew = 0L;
        while (true) {
            boolean foundNew = false;
            for (Map.Entry<String, Integer> entry : nonceToPid.entrySet()) {
                int pid = entry.getValue();
                if (answered.containsKey(pid)) {
                    continue;
                }
                JSONObject response = readResponse(dir, entry.getKey(), pid);
                if (response != null) {
                    responses.add(response);
                    answered.put(pid, Boolean.TRUE);
                    foundNew = true;
                }
            }
            long now = System.currentTimeMillis();
            if (foundNew) {
                lastNew = now;
            }
            if (now >= deadline || answered.size() >= nonceToPid.size()) {
                break;
            }
            // Stop early once answers settled, but leave enough slack for a guest whose
            // FileObserver missed the event and has to pick the request up on its next poll.
            if (lastNew > 0L && now - lastNew >= 3500L) {
                break;
            }
            sleepQuietly(100L);
        }

        for (String nonce : nonceToPid.keySet()) {
            deleteNonce(dir, nonce);
            deleteResponse(dir, nonce, nonceToPid.get(nonce));
        }
        return responses;
    }

    /**
     * Convenience wrapper used by the host console.
     */
    public static List<JSONObject> queryProcesses(List<Integer> pids, long timeoutMs) {
        return queryProcesses(ensureMailboxDir(), pids, timeoutMs);
    }

    /**
     * Returns pids of running guest processes ({@code <hostPackage>:p<N>}) visible to this process.
     */
    public static List<GuestProcess> listRunningGuestProcesses() {
        List<GuestProcess> result = new ArrayList<>();
        try {
            Context context = BlackBoxCore.getContext();
            if (context == null) {
                return result;
            }
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) {
                return result;
            }
            String prefix = BlackBoxCore.getHostPkg() + ":p";
            List<ActivityManager.RunningAppProcessInfo> running = am.getRunningAppProcesses();
            if (running == null) {
                return result;
            }
            for (ActivityManager.RunningAppProcessInfo info : running) {
                if (info == null || info.processName == null || !info.processName.startsWith(prefix)) {
                    continue;
                }
                GuestProcess process = new GuestProcess();
                process.pid = info.pid;
                process.processName = info.processName;
                try {
                    process.bpid = Integer.parseInt(info.processName.substring(prefix.length()));
                } catch (Throwable t) {
                    process.bpid = -1;
                }
                result.add(process);
            }
        } catch (Throwable t) {
            Slog.w(TAG, "Unable to list running guest processes", t);
        }
        Collections.sort(result, new Comparator<GuestProcess>() {
            @Override
            public int compare(GuestProcess a, GuestProcess b) {
                return Integer.compare(a.bpid, b.bpid);
            }
        });
        return result;
    }

    public static void cleanupStale(File dir, long maxAgeMs) {
        if (dir == null) {
            return;
        }
        try {
            File[] files = dir.listFiles();
            if (files == null) {
                return;
            }
            long now = System.currentTimeMillis();
            for (File file : files) {
                if (file == null || !file.isFile()) {
                    continue;
                }
                String name = file.getName();
                if (!name.endsWith(REQUEST_SUFFIX) && !name.endsWith(TMP_SUFFIX)) {
                    continue;
                }
                long age = now - file.lastModified();
                long limit = name.endsWith(TMP_SUFFIX) ? 10000L : maxAgeMs;
                if (age > limit) {
                    //noinspection ResultOfMethodCallIgnored
                    file.delete();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    public static void deleteNonce(File dir, String nonce) {
        if (dir == null || nonce == null) {
            return;
        }
        try {
            //noinspection ResultOfMethodCallIgnored
            new File(dir, nonce + REQUEST_SUFFIX).delete();
        } catch (Throwable ignored) {
        }
    }

    public static void deleteResponse(File dir, String nonce, int pid) {
        if (dir == null || nonce == null) {
            return;
        }
        try {
            //noinspection ResultOfMethodCallIgnored
            new File(dir, responseName(nonce, pid)).delete();
        } catch (Throwable ignored) {
        }
    }

    public static String responseName(String nonce, int pid) {
        return nonce + "." + pid + REQUEST_SUFFIX;
    }

    /**
     * Writes {@code data} to {@code target} via a temporary file + rename. Falls back to a direct
     * write when rename is not supported.
     */
    public static boolean writeAtomic(File target, byte[] data) {
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            return false;
        }
        File tmp = new File(parent, "." + target.getName() + "." + android.os.Process.myPid()
                + TMP_SUFFIX);
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(tmp);
            out.write(data);
            out.flush();
            try {
                out.getFD().sync();
            } catch (Throwable ignored) {
            }
            out.close();
            out = null;
            if (tmp.renameTo(target)) {
                return true;
            }
        } catch (Throwable t) {
            Slog.w(TAG, "Atomic write failed for " + target.getName(), t);
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
            }
        }
        // Fallback: direct write (should not normally be reached).
        try {
            FileOutputStream direct = new FileOutputStream(target);
            try {
                direct.write(data);
                direct.flush();
            } finally {
                direct.close();
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return true;
        } catch (Throwable t) {
            Slog.w(TAG, "Direct write failed for " + target.getName(), t);
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }
    }

    public static String readText(File file) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(file);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
                if (out.size() > 1024 * 1024) {
                    return null;
                }
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static boolean scanResponses(File dir, String nonce, List<JSONObject> out,
                                         Map<Integer, Boolean> seen) {
        boolean foundNew = false;
        File[] files = dir.listFiles();
        if (files == null) {
            return false;
        }
        String prefix = nonce + ".";
        for (File file : files) {
            if (file == null) {
                continue;
            }
            String name = file.getName();
            if (!name.startsWith(prefix) || !name.endsWith(REQUEST_SUFFIX)) {
                continue;
            }
            String middle = name.substring(prefix.length(), name.length() - REQUEST_SUFFIX.length());
            int pid;
            try {
                pid = Integer.parseInt(middle);
            } catch (Throwable t) {
                continue;
            }
            if (seen.containsKey(pid)) {
                continue;
            }
            JSONObject response = readResponse(dir, nonce, pid);
            if (response != null) {
                out.add(response);
                seen.put(pid, Boolean.TRUE);
                foundNew = true;
            }
        }
        return foundNew;
    }

    private static JSONObject readResponse(File dir, String nonce, int pid) {
        File file = new File(dir, responseName(nonce, pid));
        if (!file.isFile() || file.length() <= 0) {
            return null;
        }
        String text = readText(file);
        if (text == null || text.isEmpty()) {
            return null;
        }
        try {
            return new JSONObject(text);
        } catch (Throwable t) {
            return null;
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
