package top.niunaijun.blackbox.fake.control;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Host-side audit log for control API calls. One JSON object per line in
 * {@code <host files>/vr-debug/control-access.log}. The log never contains the auth token.
 */
public final class ControlLog {
    private static final long MAX_LOG_BYTES = 2L * 1024L * 1024L;
    private static final Object LOCK = new Object();

    private ControlLog() {
    }

    public static void record(String method, String summary, boolean ok, String error,
                              String remote, long elapsedMs) {
        try {
            JSONObject entry = new JSONObject();
            entry.put("time", System.currentTimeMillis());
            entry.put("method", method == null ? "" : method);
            entry.put("summary", abbreviate(summary, 512));
            entry.put("ok", ok);
            if (!ok && error != null) {
                entry.put("error", abbreviate(error, 512));
            }
            entry.put("remote", remote == null ? "" : remote);
            entry.put("elapsedMs", elapsedMs);
            byte[] line = (entry.toString() + "\n").getBytes(StandardCharsets.UTF_8);
            synchronized (LOCK) {
                File file = ControlConfig.getLogFile();
                if (file == null) {
                    return;
                }
                File parent = file.getParentFile();
                if (parent != null && !parent.isDirectory()) {
                    //noinspection ResultOfMethodCallIgnored
                    parent.mkdirs();
                }
                if (file.isFile() && file.length() + line.length > MAX_LOG_BYTES) {
                    File old = new File(file.getParentFile(), file.getName() + ".1");
                    //noinspection ResultOfMethodCallIgnored
                    old.delete();
                    //noinspection ResultOfMethodCallIgnored
                    file.renameTo(old);
                }
                FileOutputStream out = new FileOutputStream(file, true);
                try {
                    out.write(line);
                } finally {
                    out.close();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    public static String tail(int limit) {
        int max = Math.max(1, Math.min(limit <= 0 ? 100 : limit, 2000));
        List<String> lines = new ArrayList<>();
        synchronized (LOCK) {
            File file = ControlConfig.getLogFile();
            if (file == null || !file.isFile()) {
                return "";
            }
            try {
                BufferedReader reader = new BufferedReader(new InputStreamReader(
                        new FileInputStream(file), StandardCharsets.UTF_8));
                try {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        lines.add(line);
                        if (lines.size() > max * 2) {
                            lines = new ArrayList<>(lines.subList(lines.size() - max, lines.size()));
                        }
                    }
                } finally {
                    reader.close();
                }
            } catch (Throwable t) {
                return "";
            }
        }
        int start = Math.max(0, lines.size() - max);
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < lines.size(); i++) {
            if (i > start) {
                sb.append('\n');
            }
            sb.append(lines.get(i));
        }
        return sb.toString();
    }

    public static void clear() {
        synchronized (LOCK) {
            File file = ControlConfig.getLogFile();
            if (file != null && file.isFile()) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
        }
    }

    private static String abbreviate(String text, int max) {
        if (text == null) {
            return "";
        }
        if (text.length() <= max) {
            return text;
        }
        return text.substring(0, max) + "...";
    }

    public static String formatTime(long millis) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(millis));
    }
}
