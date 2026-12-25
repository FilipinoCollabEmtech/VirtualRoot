package top.niunaijun.blackbox.fake.control;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.security.SecureRandom;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.fake.debug.VirtualRootDebugMailbox;

/**
 * Persistent configuration for the external control surface.
 *
 * <p>Stored as JSON at {@code <host files>/vr-debug/control-config.json} so it can be inspected
 * and edited from the Debug Console or by advanced users. The token is generated on first use and
 * is required for every HTTP / socket request.</p>
 */
public final class ControlConfig {
    public static final String FILE_NAME = "control-config.json";
    public static final String TRANSFERS_DIR_NAME = "transfers";
    public static final String LOG_FILE_NAME = "control-access.log";
    public static final String SOCKET_NAME = "virtualroot-control";

    public static final String DEFAULT_BIND = "127.0.0.1";
    public static final int DEFAULT_PORT = 8765;

    public boolean enabled = true;
    public String token = "";
    public String bind = DEFAULT_BIND;
    public int port = DEFAULT_PORT;
    /** When true every mutating method (fs writes, memory writes, ...) is rejected. */
    public boolean readOnly = true;
    /** Memory writes additionally require this flag even when readOnly is false. */
    public boolean allowMemoryWrite = false;
    /** Abstract Unix socket listener (android.net.LocalServerSocket). */
    public boolean socketEnabled = true;

    public static File getDebugDir() {
        return VirtualRootDebugMailbox.getDebugDir();
    }

    public static File getConfigFile() {
        File dir = getDebugDir();
        return dir == null ? null : new File(dir, FILE_NAME);
    }

    public static File getTransfersDir() {
        File dir = getDebugDir();
        if (dir == null) {
            return null;
        }
        File transfers = new File(dir, TRANSFERS_DIR_NAME);
        if (!transfers.isDirectory() && !transfers.mkdirs() && !transfers.isDirectory()) {
            return null;
        }
        return transfers;
    }

    public static File getLogFile() {
        File dir = getDebugDir();
        return dir == null ? null : new File(dir, LOG_FILE_NAME);
    }

    public static String randomToken() {
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    public static ControlConfig defaults() {
        ControlConfig config = new ControlConfig();
        config.token = randomToken();
        return config;
    }

    public static synchronized ControlConfig load() {
        ControlConfig config = defaults();
        File file = getConfigFile();
        if (file == null) {
            return config;
        }
        if (file.isFile()) {
            String text = VirtualRootDebugMailbox.readText(file);
            if (text != null && !text.isEmpty()) {
                try {
                    JSONObject o = new JSONObject(text);
                    config.enabled = o.optBoolean("enabled", config.enabled);
                    String token = o.optString("token", "");
                    if (token != null && !token.trim().isEmpty()) {
                        config.token = token.trim();
                    }
                    String bind = o.optString("bind", config.bind);
                    if (bind != null && !bind.trim().isEmpty()) {
                        config.bind = bind.trim();
                    }
                    int port = o.optInt("port", config.port);
                    if (port >= 1024 && port <= 65535) {
                        config.port = port;
                    }
                    config.readOnly = o.optBoolean("readOnly", config.readOnly);
                    config.allowMemoryWrite = o.optBoolean("allowMemoryWrite", config.allowMemoryWrite);
                    config.socketEnabled = o.optBoolean("socketEnabled", config.socketEnabled);
                } catch (Throwable ignored) {
                    // Corrupt file: fall back to defaults and rewrite below.
                }
            }
        }
        save(config);
        return config;
    }

    public static synchronized void save(ControlConfig config) {
        if (config == null) {
            return;
        }
        File file = getConfigFile();
        if (file == null) {
            return;
        }
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        try {
            VirtualRootDebugMailbox.writeAtomic(file,
                    config.toJson(true).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
    }

    public JSONObject toJson(boolean includeToken) {
        JSONObject o = new JSONObject();
        try {
            o.put("enabled", enabled);
            if (includeToken) {
                o.put("token", token);
            }
            o.put("bind", bind);
            o.put("port", port);
            o.put("readOnly", readOnly);
            o.put("allowMemoryWrite", allowMemoryWrite);
            o.put("socketEnabled", socketEnabled);
            File f = getConfigFile();
            if (f != null) {
                o.put("configFile", f.getAbsolutePath());
            }
        } catch (Throwable ignored) {
        }
        return o;
    }

    public ControlConfig copy() {
        ControlConfig c = new ControlConfig();
        c.enabled = enabled;
        c.token = token;
        c.bind = bind;
        c.port = port;
        c.readOnly = readOnly;
        c.allowMemoryWrite = allowMemoryWrite;
        c.socketEnabled = socketEnabled;
        return c;
    }

    public static Context hostContext() {
        return BlackBoxCore.getContext();
    }
}
