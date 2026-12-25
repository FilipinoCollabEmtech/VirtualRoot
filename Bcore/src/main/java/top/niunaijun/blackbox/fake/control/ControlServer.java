package top.niunaijun.blackbox.fake.control;

import android.content.Context;
import android.net.LocalServerSocket;
import android.net.LocalSocket;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import top.niunaijun.blackbox.utils.Slog;

/**
 * External control surface of VirtualRoot. Two authenticated JSON-RPC 2.0 transports share the
 * same {@link ControlApi} dispatcher:
 *
 * <ul>
 *   <li><b>HTTP</b> ({@code ServerSocket} on {@code config.bind:config.port}, default
 *       {@code 127.0.0.1:8765}). {@code GET /capabilities} returns the capability document,
 *       {@code POST /rpc} accepts a JSON-RPC request (or batch). Use
 *       {@code adb forward tcp:8765 tcp:8765} to reach it from a desktop.</li>
 *   <li><b>Abstract Unix socket</b> ({@code LocalServerSocket} named
 *       {@code virtualroot-control-<hostPackage>}) that speaks newline-delimited JSON-RPC
 *       request/response lines for in-device clients.</li>
 * </ul>
 *
 * <p>Both require the token from {@code <host files>/vr-debug/control-config.json}.</p>
 */
public final class ControlServer {
    private static final String TAG = "VRControlServer";

    private static final int MAX_HEADER_BYTES = 64 * 1024;
    private static final int MAX_BODY_BYTES = 32 * 1024 * 1024;
    private static final int SOCKET_TIMEOUT_MS = 30000;

    private static final Object LOCK = new Object();
    private static volatile ControlConfig sConfig = ControlConfig.defaults();
    private static volatile boolean sHttpRunning;
    private static volatile String sHttpError = "";
    private static volatile boolean sSocketRunning;
    private static volatile String sSocketError = "";
    private static volatile boolean sStarted;
    private static ServerSocket sServerSocket;
    private static LocalServerSocket sLocalServer;

    private ControlServer() {
    }

    public static ControlConfig getConfig() {
        return sConfig;
    }

    public static boolean isStarted() {
        return sStarted;
    }

    /**
     * The control server must live in the main host process only. The host package also runs
     * secondary processes (for example the {@code :black} daemon) that instantiate the same
     * {@code Application} class; starting a second listener there would fight over the port and
     * would not see configuration changes made from the UI process.
     */
    public static boolean isMainProcess() {
        FileInputStream in = null;
        try {
            in = new FileInputStream("/proc/self/cmdline");
            byte[] buf = new byte[256];
            int n = in.read(buf);
            if (n <= 0) {
                return true;
            }
            int len = 0;
            while (len < n && buf[len] != 0) {
                len++;
            }
            String name = new String(buf, 0, len, StandardCharsets.UTF_8);
            return !name.isEmpty() && name.indexOf(':') < 0;
        } catch (Throwable t) {
            return true;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * Loads the persisted configuration and starts the listeners if enabled. Safe to call more
     * than once (e.g. from {@code Application.onCreate} and {@code MainActivity.onCreate}).
     * No-op in secondary host processes.
     */
    public static void start(Context context) {
        if (!isMainProcess()) {
            return;
        }
        synchronized (LOCK) {
            ControlConfig loaded = ControlConfig.load();
            sConfig = loaded;
            sStarted = true;
            startListenersLocked(loaded);
        }
    }

    /** Persists and applies a new configuration, restarting listeners when required. */
    public static void applyConfig(ControlConfig next) {
        if (next == null || !isMainProcess()) {
            return;
        }
        synchronized (LOCK) {
            ControlConfig old = sConfig;
            sConfig = next;
            boolean transportChanged = old == null
                    || old.enabled != next.enabled
                    || old.socketEnabled != next.socketEnabled
                    || old.port != next.port
                    || !old.bind.equals(next.bind);
            if (transportChanged) {
                stopListenersLocked();
                if (sStarted || next.enabled || next.socketEnabled) {
                    sStarted = true;
                    startListenersLocked(next);
                }
            }
        }
    }

    /** Called after the user edits the config file by hand; reloads it from disk. */
    public static void reload() {
        if (!isMainProcess()) {
            return;
        }
        applyConfig(ControlConfig.load());
    }

    public static void stop() {
        if (!isMainProcess()) {
            return;
        }
        synchronized (LOCK) {
            sStarted = false;
            stopListenersLocked();
        }
    }

    private static void stopListenersLocked() {
        try {
            VirtualRootTriggers.stopEngine();
        } catch (Throwable ignored) {
        }
        if (sServerSocket != null) {
            try {
                sServerSocket.close();
            } catch (Throwable ignored) {
            }
            sServerSocket = null;
        }
        if (sLocalServer != null) {
            try {
                sLocalServer.close();
            } catch (Throwable ignored) {
            }
            sLocalServer = null;
        }
        sHttpRunning = false;
        sSocketRunning = false;
    }

    private static void startListenersLocked(ControlConfig config) {
        sHttpError = "";
        sSocketError = "";
        if (config.enabled) {
            startHttpLocked(config);
        }
        if (config.socketEnabled) {
            startSocketLocked(config);
        }
        try {
            VirtualRootTriggers.startEngine();
        } catch (Throwable ignored) {
        }
    }

    private static void startHttpLocked(final ControlConfig config) {
        try {
            final ServerSocket server = new ServerSocket();
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(InetAddress.getByName(config.bind), config.port), 32);
            sServerSocket = server;
            sHttpRunning = true;
            Thread thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    acceptHttpLoop(server);
                }
            }, "vr-control-http");
            thread.setDaemon(true);
            thread.start();
            Slog.d(TAG, "Control HTTP listening on " + config.bind + ":" + config.port);
        } catch (Throwable t) {
            sHttpRunning = false;
            sHttpError = t.getClass().getSimpleName() + ": " + t.getMessage();
            Slog.w(TAG, "Unable to start HTTP control listener: " + sHttpError);
        }
    }

    private static void startSocketLocked(final ControlConfig config) {
        try {
            final LocalServerSocket local = new LocalServerSocket(ControlApi.socketName());
            sLocalServer = local;
            sSocketRunning = true;
            Thread thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    acceptSocketLoop(local);
                }
            }, "vr-control-socket");
            thread.setDaemon(true);
            thread.start();
            Slog.d(TAG, "Control socket listening on " + ControlApi.socketName());
        } catch (Throwable t) {
            sSocketRunning = false;
            sSocketError = t.getClass().getSimpleName() + ": " + t.getMessage();
            Slog.w(TAG, "Unable to start socket control listener: " + sSocketError);
        }
    }

    // ---------------------------------------------------------------------------------------
    // Status (used by the Debug Console UI)
    // ---------------------------------------------------------------------------------------

    public static JSONObject statusJson() {
        ControlConfig c = sConfig;
        JSONObject o = new JSONObject();
        try {
            o.put("started", sStarted);
            o.put("config", c.toJson(true));
            o.put("httpRunning", sHttpRunning);
            o.put("httpError", sHttpError);
            o.put("socketRunning", sSocketRunning);
            o.put("socketError", sSocketError);
            o.put("socketName", ControlApi.socketName());
            o.put("apiVersion", ControlApi.API_VERSION);
            File f = ControlConfig.getConfigFile();
            o.put("configFile", f == null ? "" : f.getAbsolutePath());
            File l = ControlConfig.getLogFile();
            o.put("logFile", l == null ? "" : l.getAbsolutePath());
        } catch (Throwable ignored) {
        }
        return o;
    }

    // ---------------------------------------------------------------------------------------
    // HTTP transport
    // ---------------------------------------------------------------------------------------

    private static void acceptHttpLoop(ServerSocket server) {
        while (!server.isClosed()) {
            try {
                final Socket socket = server.accept();
                Thread worker = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        handleHttpConnection(socket);
                    }
                }, "vr-control-http-conn");
                worker.setDaemon(true);
                worker.start();
            } catch (Throwable t) {
                if (server.isClosed()) {
                    break;
                }
                Slog.w(TAG, "HTTP accept failed", t);
            }
        }
        if (sServerSocket == server) {
            sHttpRunning = false;
        }
    }

    private static void handleHttpConnection(Socket socket) {
        String remote = "";
        try {
            remote = socket.getInetAddress() == null ? "?"
                    : socket.getInetAddress().getHostAddress() + ":" + socket.getPort();
            socket.setSoTimeout(SOCKET_TIMEOUT_MS);
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = new BufferedOutputStream(socket.getOutputStream());

            String requestLine = readLine(in, 8192);
            if (requestLine == null || requestLine.isEmpty()) {
                return;
            }
            String[] reqParts = requestLine.split(" ");
            if (reqParts.length < 2) {
                writeHttp(out, 400, "application/json; charset=utf-8",
                        bytes("{\"error\":{\"code\":-32600,\"message\":\"malformed request line\"}}"));
                return;
            }
            String httpMethod = reqParts[0].toUpperCase(Locale.US);
            String target = reqParts[1];
            Map<String, String> headers = new HashMap<String, String>();
            int headerBytes = 0;
            while (true) {
                String line = readLine(in, 8192);
                if (line == null || line.isEmpty()) {
                    break;
                }
                headerBytes += line.length();
                if (headerBytes > MAX_HEADER_BYTES) {
                    writeHttp(out, 431, "application/json; charset=utf-8",
                            bytes("{\"error\":{\"code\":-32600,\"message\":\"headers too large\"}}"));
                    return;
                }
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.put(line.substring(0, colon).trim().toLowerCase(Locale.US),
                            line.substring(colon + 1).trim());
                }
            }

            String path = target;
            String query = "";
            int q = target.indexOf('?');
            if (q >= 0) {
                path = target.substring(0, q);
                query = target.substring(q + 1);
            }
            Map<String, String> queryParams = parseQuery(query);

            if ("OPTIONS".equals(httpMethod)) {
                writeHttp(out, 204, "text/plain; charset=utf-8", new byte[0]);
                return;
            }
            if ("GET".equals(httpMethod) && "/health".equals(path)) {
                writeHttp(out, 200, "application/json; charset=utf-8",
                        bytes("{\"ok\":true,\"name\":\"" + ControlApi.API_NAME
                                + "\",\"apiVersion\":" + ControlApi.API_VERSION + "}"));
                return;
            }
            if ("GET".equals(httpMethod) && "/".equals(path)) {
                writeHttp(out, 200, "text/plain; charset=utf-8", bytes(
                        "VirtualRoot control API v" + ControlApi.API_VERSION + "\n"
                                + "GET /capabilities (auth required)\n"
                                + "POST /rpc (auth required, JSON-RPC 2.0)\n"));
                return;
            }

            boolean isCapabilities = "GET".equals(httpMethod) && "/capabilities".equals(path);
            boolean isRpc = "POST".equals(httpMethod) && "/rpc".equals(path);
            if (!isCapabilities && !isRpc) {
                writeHttp(out, 404, "application/json; charset=utf-8",
                        bytes("{\"error\":{\"code\":-32601,\"message\":\"not found\"}}"));
                return;
            }

            String token = extractToken(headers, queryParams);
            if (!ControlApi.checkToken(token, sConfig)) {
                ControlLog.record(isCapabilities ? "capabilities" : ("auth:" + path),
                        "unauthorized", false, "invalid or missing token", remote, 0);
                writeHttp(out, 401, "application/json; charset=utf-8", bytes(
                        "{\"error\":{\"code\":-32001,\"message\":\"unauthorized: missing or invalid token\"}}"));
                return;
            }

            if (isCapabilities) {
                JSONObject caps = ControlApi.capabilities(sConfig);
                ControlLog.record("capabilities", "", true, null, remote, 0);
                writeHttp(out, 200, "application/json; charset=utf-8",
                        bytes(caps.toString()));
                return;
            }

            // POST /rpc
            int contentLength = 0;
            String cl = headers.get("content-length");
            if (cl != null) {
                try {
                    contentLength = Integer.parseInt(cl.trim());
                } catch (Throwable ignored) {
                }
            }
            if (contentLength < 0 || contentLength > MAX_BODY_BYTES) {
                writeHttp(out, 413, "application/json; charset=utf-8", bytes(
                        "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32005,"
                                + "\"message\":\"request body too large\"}}"));
                return;
            }
            byte[] body = readFully(in, contentLength);
            String text = new String(body, StandardCharsets.UTF_8).trim();
            if (text.isEmpty()) {
                writeHttp(out, 200, "application/json; charset=utf-8", bytes(
                        ControlApi.errorResponse(null, ControlException.INVALID_REQUEST,
                                "empty request body").toString()));
                return;
            }
            String responseText;
            int status = 200;
            if (text.charAt(0) == '[') {
                JSONArray batch;
                try {
                    batch = new JSONArray(text);
                } catch (Throwable t) {
                    writeHttp(out, 200, "application/json; charset=utf-8", bytes(
                            ControlApi.errorResponse(null, -32700, "parse error: " + t.getMessage()).toString()));
                    return;
                }
                JSONArray responses = new JSONArray();
                for (int i = 0; i < batch.length(); i++) {
                    JSONObject req = batch.optJSONObject(i);
                    if (req == null) {
                        responses.put(ControlApi.errorResponse(null, ControlException.INVALID_REQUEST,
                                "invalid request object"));
                    } else {
                        responses.put(ControlApi.handleRpc(req, remote));
                    }
                }
                responseText = responses.toString();
            } else {
                JSONObject req;
                try {
                    req = new JSONObject(text);
                } catch (Throwable t) {
                    writeHttp(out, 200, "application/json; charset=utf-8", bytes(
                            ControlApi.errorResponse(null, -32700, "parse error: " + t.getMessage()).toString()));
                    return;
                }
                responseText = ControlApi.handleRpc(req, remote).toString();
            }
            writeHttp(out, status, "application/json; charset=utf-8", bytes(responseText));
        } catch (Throwable t) {
            // Connection reset / broken pipe: nothing useful to send.
            Slog.d(TAG, "HTTP connection error: " + t);
        } finally {
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static String extractToken(Map<String, String> headers, Map<String, String> query) {
        String auth = headers.get("authorization");
        if (auth != null) {
            String a = auth.trim();
            if (a.length() > 7 && a.substring(0, 7).equalsIgnoreCase("Bearer ")) {
                return a.substring(7).trim();
            }
            return a;
        }
        String headerToken = headers.get("x-vr-token");
        if (headerToken != null && !headerToken.trim().isEmpty()) {
            return headerToken.trim();
        }
        return query.get("token");
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> map = new HashMap<String, String>();
        if (query == null || query.isEmpty()) {
            return map;
        }
        String[] pairs = query.split("&");
        for (String pair : pairs) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            try {
                if (eq >= 0) {
                    map.put(URLDecoder.decode(pair.substring(0, eq), "UTF-8"),
                            URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
                } else {
                    map.put(URLDecoder.decode(pair, "UTF-8"), "");
                }
            } catch (Throwable ignored) {
            }
        }
        return map;
    }

    private static String readLine(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                break;
            }
            if (b == '\r') {
                continue;
            }
            if (out.size() >= maxBytes) {
                throw new IOException("line too long");
            }
            out.write(b);
        }
        if (b == -1 && out.size() == 0) {
            return null;
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static byte[] readFully(InputStream in, int length) throws IOException {
        byte[] buf = new byte[length];
        int off = 0;
        while (off < length) {
            int n = in.read(buf, off, length - off);
            if (n < 0) {
                break;
            }
            off += n;
        }
        if (off == length) {
            return buf;
        }
        byte[] out = new byte[off];
        System.arraycopy(buf, 0, out, 0, off);
        return out;
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static void writeHttp(OutputStream out, int status, String contentType, byte[] body)
            throws IOException {
        String reason;
        switch (status) {
            case 200:
                reason = "OK";
                break;
            case 204:
                reason = "No Content";
                break;
            case 400:
                reason = "Bad Request";
                break;
            case 401:
                reason = "Unauthorized";
                break;
            case 404:
                reason = "Not Found";
                break;
            case 413:
                reason = "Payload Too Large";
                break;
            case 431:
                reason = "Request Header Fields Too Large";
                break;
            default:
                reason = "Error";
                break;
        }
        StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n");
        head.append("Content-Type: ").append(contentType).append("\r\n");
        head.append("Content-Length: ").append(body.length).append("\r\n");
        head.append("Cache-Control: no-store\r\n");
        head.append("X-Content-Type-Options: nosniff\r\n");
        head.append("Connection: close\r\n\r\n");
        out.write(head.toString().getBytes(StandardCharsets.US_ASCII));
        if (body.length > 0) {
            out.write(body);
        }
        out.flush();
    }

    // ---------------------------------------------------------------------------------------
    // Abstract Unix socket transport (newline-delimited JSON-RPC)
    // ---------------------------------------------------------------------------------------

    private static void acceptSocketLoop(LocalServerSocket server) {
        while (true) {
            try {
                final LocalSocket client = server.accept();
                Thread worker = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        handleSocketConnection(client);
                    }
                }, "vr-control-socket-conn");
                worker.setDaemon(true);
                worker.start();
            } catch (Throwable t) {
                if (sLocalServer != server) {
                    break;
                }
                Slog.w(TAG, "socket accept failed", t);
                break;
            }
        }
        if (sLocalServer == server) {
            sSocketRunning = false;
        }
    }

    private static void handleSocketConnection(LocalSocket client) {
        String remote = "socket:local";
        try {
            BufferedReader reader = new BufferedReader(new InputStreamReader(
                    client.getInputStream(), StandardCharsets.UTF_8));
            Writer writer = new OutputStreamWriter(client.getOutputStream(), StandardCharsets.UTF_8);
            String line;
            while ((line = reader.readLine()) != null) {
                String text = line.trim();
                if (text.isEmpty()) {
                    continue;
                }
                JSONObject req;
                try {
                    req = new JSONObject(text);
                } catch (Throwable t) {
                    writer.write(ControlApi.errorResponse(null, -32700,
                            "parse error: " + t.getMessage()).toString());
                    writer.write('\n');
                    writer.flush();
                    continue;
                }
                Object id = req.opt("id");
                String token = req.optString("token", "");
                if (token.isEmpty()) {
                    JSONObject auth = req.optJSONObject("auth");
                    if (auth != null) {
                        token = auth.optString("token", "");
                    }
                }
                JSONObject response;
                if (!ControlApi.checkToken(token, sConfig)) {
                    ControlLog.record("socket:" + req.optString("method", ""), "unauthorized", false,
                            "invalid or missing token", remote, 0);
                    response = ControlApi.errorResponse(id, -32001,
                            "unauthorized: missing or invalid token");
                } else {
                    response = ControlApi.handleRpc(req, remote);
                }
                writer.write(response.toString());
                writer.write('\n');
                writer.flush();
            }
        } catch (Throwable t) {
            Slog.d(TAG, "socket connection ended: " + t);
        } finally {
            try {
                client.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** Small debug helper: one-shot request through the socket transport (used for self-tests). */
    public static String describeStatus() {
        JSONObject s = statusJson();
        return String.format(Locale.US,
                "started=%s httpRunning=%s httpError=%s socketRunning=%s socketError=%s",
                s.optBoolean("started"), s.optBoolean("httpRunning"), s.optString("httpError", ""),
                s.optBoolean("socketRunning"), s.optString("socketError", ""));
    }
}
