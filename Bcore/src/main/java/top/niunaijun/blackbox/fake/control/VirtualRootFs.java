package top.niunaijun.blackbox.fake.control;

import android.system.Os;
import android.system.OsConstants;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import top.niunaijun.blackbox.core.env.BEnvironment;

/**
 * Guest filesystem bridge. Exposes every guest's virtual storage as real, host-readable paths:
 *
 * <pre>
 *   /data/data/&lt;pkg&gt;/...          -&gt; &lt;vroot&gt;/data/user/&lt;userId&gt;/&lt;pkg&gt;/...
 *   /sdcard/...                     -&gt; &lt;externalRoot&gt;/storage/emulated/&lt;userId&gt;/...
 *   /sdcard/Android/data/&lt;pkg&gt;/...  -&gt; &lt;externalRoot&gt;/storage/emulated/&lt;userId&gt;/Android/data/&lt;pkg&gt;/...
 * </pre>
 *
 * <p>Every path supplied by a client is resolved and canonicalized and must stay inside the
 * selected guest root. Symlinks that point outside the root are rejected.</p>
 */
public final class VirtualRootFs {
    public static final int MAX_READ = 1024 * 1024;
    public static final long MAX_TRANSFER_BYTES = 512L * 1024L * 1024L;
    public static final int MAX_INLINE_ZIP_BYTES = 8 * 1024 * 1024;
    private static final int MAX_LIST_ENTRIES = 20000;
    private static final String[] SCOPES = {"data", "external", "externalData", "app", "obb"};

    private VirtualRootFs() {
    }

    public static final class Resolved {
        public String packageName;
        public int userId;
        public String scope;
        public File root;
        public File real;
        public String rel;
        public String virtualPath;
    }

    // ---------------------------------------------------------------------------------------
    // Resolution
    // ---------------------------------------------------------------------------------------

    public static Resolved resolve(JSONObject params) throws ControlException {
        String pkg = str(params, "package", "");
        int userId = intVal(params, "userId", 0);
        String scope = str(params, "scope", "data");
        String path = str(params, "path", "");
        if (path == null) {
            path = "";
        }
        path = path.trim();
        if (!path.isEmpty() && path.charAt(0) == '/') {
            String[] absolute = splitPath(path);
            if (absolute.length >= 3 && "data".equals(absolute[0]) && "data".equals(absolute[1])) {
                String pathPkg = absolute[2];
                if (!pkg.isEmpty() && !pkg.equals(pathPkg)) {
                    throw ControlException.invalid("path package " + pathPkg + " does not match package " + pkg);
                }
                pkg = pathPkg;
                return resolveUnder(pkg, userId, "data", joinFrom(absolute, 3));
            }
            if (absolute.length >= 4 && "data".equals(absolute[0]) && "user".equals(absolute[1])) {
                String pathPkg = absolute[3];
                if (!pkg.isEmpty() && !pkg.equals(pathPkg)) {
                    throw ControlException.invalid("path package " + pathPkg + " does not match package " + pkg);
                }
                int pathUser = userId;
                try {
                    pathUser = Integer.parseInt(absolute[2]);
                } catch (Throwable ignored) {
                }
                return resolveUnder(pathPkg, pathUser, "data", joinFrom(absolute, 4));
            }
            if (absolute.length >= 1 && "sdcard".equals(absolute[0])) {
                return resolveUnder(requirePackage(pkg), userId, "external", joinFrom(absolute, 1));
            }
            if (absolute.length >= 3 && "storage".equals(absolute[0]) && "emulated".equals(absolute[1])) {
                return resolveUnder(requirePackage(pkg), userId, "external", joinFrom(absolute, 3));
            }
            if (absolute.length >= 3 && "storage".equals(absolute[0]) && "self".equals(absolute[1])
                    && "primary".equals(absolute[2])) {
                return resolveUnder(requirePackage(pkg), userId, "external", joinFrom(absolute, 3));
            }
            throw ControlException.invalid("unsupported virtual path: " + path
                    + " (expected /data/data/<pkg>, /data/user/<n>/<pkg> or /sdcard)");
        }
        return resolveUnder(requirePackage(pkg), userId, scope, path);
    }

    private static String requirePackage(String pkg) throws ControlException {
        if (pkg == null || pkg.trim().isEmpty()) {
            throw ControlException.invalid("package is required");
        }
        return pkg.trim();
    }

    private static Resolved resolveUnder(String pkg, int userId, String scope, String rel)
            throws ControlException {
        if (pkg == null || pkg.isEmpty() || pkg.contains("/") || pkg.contains("\\")
                || ".".equals(pkg) || "..".equals(pkg)) {
            throw ControlException.invalid("invalid package name");
        }
        if (!isKnownScope(scope)) {
            throw ControlException.invalid("unknown scope: " + scope + " (use data, external, externalData, app or obb)");
        }
        File root = canonical(rootFor(pkg, userId, scope));
        String normRel = normalizeRelative(rel);
        File target = normRel.isEmpty() ? root : new File(root, normRel);
        File real;
        try {
            real = canonicalWithParents(target);
        } catch (IOException e) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "cannot resolve path: " + e.getMessage());
        }
        if (!isWithin(root, real)) {
            throw ControlException.invalid("path escapes guest root: " + rel);
        }
        try {
            real = real.getCanonicalFile();
        } catch (IOException ignored) {
        }
        if (!isWithin(root, real)) {
            throw ControlException.invalid("path escapes guest root: " + rel);
        }
        Resolved r = new Resolved();
        r.packageName = pkg;
        r.userId = userId;
        r.scope = scope;
        r.root = root;
        r.real = real;
        r.rel = relativize(root, real);
        r.virtualPath = virtualPath(pkg, scope, r.rel);
        return r;
    }

    private static boolean isKnownScope(String scope) {
        for (String s : SCOPES) {
            if (s.equals(scope)) {
                return true;
            }
        }
        return false;
    }

    private static File rootFor(String pkg, int userId, String scope) {
        if ("external".equals(scope)) {
            return BEnvironment.getExternalUserDir(userId);
        }
        if ("externalData".equals(scope)) {
            return BEnvironment.getExternalDataDir(pkg, userId);
        }
        if ("app".equals(scope)) {
            return BEnvironment.getAppDir(pkg);
        }
        if ("obb".equals(scope)) {
            return BEnvironment.getExternalObbDir(pkg, userId);
        }
        return BEnvironment.getDataDir(pkg, userId);
    }

    private static String virtualPath(String pkg, String scope, String rel) {
        String base;
        if ("external".equals(scope)) {
            base = "/sdcard";
        } else if ("externalData".equals(scope)) {
            base = "/sdcard/Android/data/" + pkg;
        } else if ("app".equals(scope)) {
            base = "/data/app/" + pkg;
        } else if ("obb".equals(scope)) {
            base = "/sdcard/Android/obb/" + pkg;
        } else {
            base = "/data/data/" + pkg;
        }
        return rel.isEmpty() ? base : base + "/" + rel;
    }

    private static String[] splitPath(String path) {
        String normalized = path.replace('\\', '/');
        String[] raw = normalized.split("/");
        List<String> parts = new ArrayList<>();
        for (String p : raw) {
            if (p != null && !p.isEmpty()) {
                parts.add(p);
            }
        }
        return parts.toArray(new String[0]);
    }

    private static String joinFrom(String[] parts, int start) {
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < parts.length; i++) {
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(parts[i]);
        }
        return sb.toString();
    }

    private static String normalizeRelative(String rel) throws ControlException {
        if (rel == null || rel.isEmpty()) {
            return "";
        }
        String[] parts = splitPath(rel);
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (".".equals(part)) {
                continue;
            }
            if ("..".equals(part)) {
                throw ControlException.invalid("path must not contain '..'");
            }
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(part);
        }
        return sb.toString();
    }

    private static File canonical(File file) {
        try {
            return file.getCanonicalFile();
        } catch (IOException e) {
            return file.getAbsoluteFile();
        }
    }

    private static boolean isSymlink(File file) {
        try {
            return OsConstants.S_ISLNK(Os.lstat(file.getAbsolutePath()).st_mode);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Canonicalizes the deepest existing (or symlink) ancestor and re-appends the missing tail.
     */
    private static File canonicalWithParents(File file) throws IOException {
        File abs = file.getAbsoluteFile();
        LinkedList<String> missing = new LinkedList<>();
        File cur = abs;
        while (cur != null && !cur.exists() && !isSymlink(cur)) {
            missing.addFirst(cur.getName());
            cur = cur.getParentFile();
        }
        if (cur == null) {
            return abs;
        }
        File canon = cur.getCanonicalFile();
        for (String name : missing) {
            canon = new File(canon, name);
        }
        return canon;
    }

    private static boolean isWithin(File root, File candidate) {
        String r = root.getPath();
        String c = candidate.getPath();
        if (c.equals(r)) {
            return true;
        }
        String prefix = r.endsWith(File.separator) ? r : r + File.separator;
        return c.startsWith(prefix);
    }

    private static String relativize(File root, File file) {
        String r = root.getPath();
        String f = file.getPath();
        if (f.equals(r)) {
            return "";
        }
        String prefix = r.endsWith(File.separator) ? r : r + File.separator;
        if (f.startsWith(prefix)) {
            return f.substring(prefix.length()).replace(File.separatorChar, '/');
        }
        return file.getName();
    }

    // ---------------------------------------------------------------------------------------
    // Read operations
    // ---------------------------------------------------------------------------------------

    public static JSONObject resolveInfo(JSONObject params) throws ControlException {
        Resolved r = resolve(params);
        JSONObject o = baseInfo(r);
        put(o, "exists", r.real.exists());
        put(o, "isDirectory", r.real.isDirectory());
        put(o, "isFile", r.real.isFile());
        put(o, "roots", rootsJson(r.packageName, r.userId));
        return o;
    }

    public static JSONObject rootsJson(String pkg, int userId) {
        JSONObject roots = new JSONObject();
        try {
            roots.put("data", canonical(BEnvironment.getDataDir(pkg, userId)).getAbsolutePath());
            roots.put("external", canonical(BEnvironment.getExternalUserDir(userId)).getAbsolutePath());
            roots.put("externalData", canonical(BEnvironment.getExternalDataDir(pkg, userId)).getAbsolutePath());
            roots.put("app", canonical(BEnvironment.getAppDir(pkg)).getAbsolutePath());
            roots.put("obb", canonical(BEnvironment.getExternalObbDir(pkg, userId)).getAbsolutePath());
            roots.put("virtualData", "/data/data/" + pkg);
            roots.put("virtualExternal", "/sdcard");
            roots.put("virtualExternalData", "/sdcard/Android/data/" + pkg);
        } catch (Throwable ignored) {
        }
        return roots;
    }

    private static JSONObject baseInfo(Resolved r) throws ControlException {
        JSONObject o = new JSONObject();
        try {
            o.put("package", r.packageName);
            o.put("userId", r.userId);
            o.put("scope", r.scope);
            o.put("virtualPath", r.virtualPath);
            o.put("realPath", r.real.getAbsolutePath());
            o.put("root", r.root.getAbsolutePath());
            o.put("rel", r.rel);
        } catch (Throwable t) {
            throw new ControlException(ControlException.INTERNAL_ERROR, String.valueOf(t));
        }
        return o;
    }

    public static JSONObject stat(JSONObject params) throws ControlException {
        Resolved r = resolve(params);
        if (!r.real.exists()) {
            throw ControlException.notFound("not found: " + r.virtualPath);
        }
        JSONObject o = baseInfo(r);
        try {
            o.put("name", r.real.getName());
            boolean dir = r.real.isDirectory();
            boolean link = isSymlink(r.real);
            o.put("type", dir ? "dir" : (link ? "symlink" : "file"));
            o.put("isDirectory", dir);
            o.put("isFile", r.real.isFile());
            o.put("size", r.real.length());
            o.put("lastModified", r.real.lastModified());
            o.put("canRead", r.real.canRead());
            o.put("canWrite", r.real.canWrite());
            o.put("canExecute", r.real.canExecute());
            if (params != null && params.optBoolean("hash", false) && r.real.isFile()) {
                o.put("sha256", sha256(r.real));
            }
        } catch (Throwable t) {
            throw new ControlException(ControlException.INTERNAL_ERROR, String.valueOf(t));
        }
        return o;
    }

    private static String sha256(File file) {
        InputStream in = null;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            in = new FileInputStream(file);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
            byte[] digest = md.digest();
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        } finally {
            closeQuietly(in);
        }
    }

    public static JSONObject list(JSONObject params) throws ControlException {
        Resolved r = resolve(params);
        if (!r.real.exists()) {
            throw ControlException.notFound("not found: " + r.virtualPath);
        }
        if (!r.real.isDirectory()) {
            throw ControlException.invalid("not a directory: " + r.virtualPath);
        }
        boolean recursive = params != null && params.optBoolean("recursive", false);
        int maxDepth = Math.max(1, Math.min(intVal(params, "maxDepth", 8), 32));
        int offset = Math.max(0, intVal(params, "offset", 0));
        int limit = intVal(params, "limit", 1000);
        if (limit <= 0) {
            limit = 1000;
        }
        limit = Math.min(limit, 5000);

        List<JSONObject> entries = new ArrayList<>();
        try {
            if (recursive) {
                collectRecursive(r.root, r.real, 1, maxDepth, entries);
            } else {
                File[] children = r.real.listFiles();
                if (children != null) {
                    List<File> sorted = new ArrayList<>();
                    Collections.addAll(sorted, children);
                    sortFiles(sorted);
                    for (File child : sorted) {
                        if (entries.size() >= MAX_LIST_ENTRIES + offset) {
                            break;
                        }
                        entries.add(entryJson(r.root, child));
                    }
                }
            }
        } catch (Throwable t) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "list failed: " + t);
        }

        JSONObject o = baseInfo(r);
        JSONArray arr = new JSONArray();
        int total = entries.size();
        int end = Math.min(total, offset + limit);
        for (int i = offset; i < end; i++) {
            arr.put(entries.get(i));
        }
        try {
            o.put("entries", arr);
            o.put("total", total);
            o.put("offset", offset);
            o.put("limit", limit);
            o.put("truncated", total >= MAX_LIST_ENTRIES);
        } catch (Throwable ignored) {
        }
        return o;
    }

    private static void collectRecursive(File root, File dir, int depth, int maxDepth,
                                         List<JSONObject> out) {
        if (depth > maxDepth || out.size() >= MAX_LIST_ENTRIES) {
            return;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        List<File> sorted = new ArrayList<>();
        Collections.addAll(sorted, children);
        sortFiles(sorted);
        for (File child : sorted) {
            if (out.size() >= MAX_LIST_ENTRIES) {
                return;
            }
            out.add(entryJson(root, child));
            if (child.isDirectory() && !isSymlink(child)) {
                collectRecursive(root, child, depth + 1, maxDepth, out);
            }
        }
    }

    private static void sortFiles(List<File> files) {
        Collections.sort(files, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                boolean ad = a.isDirectory();
                boolean bd = b.isDirectory();
                if (ad != bd) {
                    return ad ? -1 : 1;
                }
                return a.getName().compareToIgnoreCase(b.getName());
            }
        });
    }

    private static JSONObject entryJson(File root, File child) {
        JSONObject e = new JSONObject();
        try {
            e.put("name", child.getName());
            e.put("rel", relativize(root, child));
            e.put("type", child.isDirectory() ? "dir" : (isSymlink(child) ? "symlink" : "file"));
            e.put("size", child.length());
            e.put("mtime", child.lastModified());
            e.put("readable", child.canRead());
            e.put("writable", child.canWrite());
        } catch (Throwable ignored) {
        }
        return e;
    }

    public static JSONObject read(JSONObject params) throws ControlException {
        Resolved r = resolve(params);
        return readAt(r.real, longVal(params, "offset", 0), intVal(params, "length", 65536));
    }

    private static JSONObject readAt(File file, long offset, int length) throws ControlException {
        if (!file.exists() || !file.isFile()) {
            throw ControlException.notFound("file not found: " + file.getName());
        }
        if (offset < 0) {
            throw ControlException.invalid("offset must be >= 0");
        }
        if (length <= 0) {
            length = 65536;
        }
        if (length > MAX_READ) {
            length = MAX_READ;
        }
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(file, "r");
            long size = raf.length();
            JSONObject o = new JSONObject();
            o.put("size", size);
            o.put("offset", offset);
            if (offset >= size) {
                o.put("data", "");
                o.put("bytesRead", 0);
                o.put("eof", true);
                return o;
            }
            int toRead = (int) Math.min(length, size - offset);
            byte[] buf = new byte[toRead];
            raf.seek(offset);
            int total = 0;
            while (total < toRead) {
                int n = raf.read(buf, total, toRead - total);
                if (n <= 0) {
                    break;
                }
                total += n;
            }
            byte[] out = total == toRead ? buf : java.util.Arrays.copyOf(buf, total);
            o.put("data", Base64.encodeToString(out, Base64.NO_WRAP));
            o.put("bytesRead", total);
            o.put("eof", offset + total >= size);
            return o;
        } catch (Exception e) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "read failed: " + e.getMessage());
        } finally {
            closeQuietly(raf);
        }
    }

    // ---------------------------------------------------------------------------------------
    // Write operations
    // ---------------------------------------------------------------------------------------

    public static JSONObject write(JSONObject params) throws ControlException {
        Resolved r = resolve(params);
        byte[] data;
        try {
            data = Base64.decode(str(params, "data", ""), Base64.DEFAULT);
        } catch (Throwable t) {
            throw ControlException.invalid("data is not valid base64");
        }
        boolean append = params != null && params.optBoolean("append", false);
        boolean truncate = params == null || params.optBoolean("truncate", false);
        boolean createParents = params == null || params.optBoolean("createParents", true);
        long offset = longVal(params, "offset", 0);
        if (offset < 0) {
            throw ControlException.invalid("offset must be >= 0");
        }
        File file = r.real;
        if (file.isDirectory()) {
            throw ControlException.invalid("target is a directory: " + r.virtualPath);
        }
        if (createParents) {
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
                throw new ControlException(ControlException.INTERNAL_ERROR, "cannot create parent directory for " + r.virtualPath);
            }
        }
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(file, "rw");
            long len = raf.length();
            long writeAt = append ? len : offset;
            if (truncate && writeAt == 0) {
                raf.setLength(0);
            }
            if (writeAt > raf.length()) {
                // Sparse extension by RAF.seek is allowed, but zero-fill keeps tooling predictable.
                raf.setLength(writeAt);
            }
            raf.seek(writeAt);
            raf.write(data);
            JSONObject o = baseInfo(r);
            o.put("bytesWritten", data.length);
            o.put("offset", writeAt);
            o.put("size", raf.length());
            return o;
        } catch (Exception e) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "write failed: " + e.getMessage());
        } finally {
            closeQuietly(raf);
        }
    }

    public static JSONObject mkdir(JSONObject params) throws ControlException {
        Resolved r = resolve(params);
        boolean existed = r.real.isDirectory();
        if (!existed && !r.real.mkdirs() && !r.real.isDirectory()) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "mkdir failed: " + r.virtualPath);
        }
        JSONObject o = baseInfo(r);
        put(o, "created", !existed);
        put(o, "existed", existed);
        return o;
    }

    public static JSONObject rename(JSONObject params) throws ControlException {
        Resolved from = resolve(params);
        if (!from.real.exists()) {
            throw ControlException.notFound("not found: " + from.virtualPath);
        }
        if (from.real.equals(from.root)) {
            throw ControlException.invalid("cannot rename guest root");
        }
        JSONObject dstParams = new JSONObject();
        try {
            dstParams.put("package", params.optString("package", from.packageName));
            dstParams.put("userId", from.userId);
            dstParams.put("scope", params.optString("toScope", from.scope));
            dstParams.put("path", params.optString("to", ""));
        } catch (Throwable ignored) {
        }
        String toPath = str(params, "to", "");
        if (toPath.startsWith("/")) {
            dstParams.remove("scope");
        } else if (params.has("toScope")) {
            put(dstParams, "scope", params.optString("toScope"));
        } else {
            put(dstParams, "scope", from.scope);
        }
        Resolved to = resolve(dstParams);
        if (to.real.equals(to.root)) {
            throw ControlException.invalid("cannot overwrite guest root");
        }
        if (to.real.exists() && !params.optBoolean("overwrite", true)) {
            throw ControlException.invalid("target exists: " + to.virtualPath);
        }
        File parent = to.real.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "cannot create target parent");
        }
        if (!from.real.renameTo(to.real)) {
            throw new ControlException(ControlException.INTERNAL_ERROR,
                    "rename failed: " + from.virtualPath + " -> " + to.virtualPath);
        }
        JSONObject o = new JSONObject();
        try {
            o.put("from", from.virtualPath);
            o.put("to", to.virtualPath);
            o.put("fromReal", from.real.getAbsolutePath());
            o.put("toReal", to.real.getAbsolutePath());
            o.put("renamed", true);
        } catch (Throwable ignored) {
        }
        return o;
    }

    public static JSONObject delete(JSONObject params) throws ControlException {
        Resolved r = resolve(params);
        if (!r.real.exists() && !isSymlink(r.real)) {
            throw ControlException.notFound("not found: " + r.virtualPath);
        }
        if (r.real.equals(r.root)) {
            throw ControlException.invalid("refusing to delete guest root");
        }
        boolean recursive = params != null && params.optBoolean("recursive", false);
        if (r.real.isDirectory() && !isSymlink(r.real) && !recursive) {
            File[] children = r.real.listFiles();
            if (children != null && children.length > 0) {
                throw ControlException.invalid("directory not empty (pass recursive=true): " + r.virtualPath);
            }
        }
        boolean ok = deleteRecursive(r.real);
        if (!ok) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "delete failed: " + r.virtualPath);
        }
        JSONObject o = baseInfo(r);
        put(o, "deleted", true);
        return o;
    }

    private static boolean deleteRecursive(File file) {
        if (isSymlink(file)) {
            return file.delete();
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursive(child);
                }
            }
        }
        return file.delete();
    }

    // ---------------------------------------------------------------------------------------
    // Transfers (upload / download staging area)
    // ---------------------------------------------------------------------------------------

    private static String safeTransferName(String name) throws ControlException {
        if (name == null || name.length() == 0 || name.length() > 80) {
            throw ControlException.invalid("invalid transfer name");
        }
        char first = name.charAt(0);
        if (!((first >= 'a' && first <= 'z') || (first >= 'A' && first <= 'Z') || (first >= '0' && first <= '9'))) {
            throw ControlException.invalid("transfer name must start with a letter or digit");
        }
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            boolean ok = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9') || ch == '.' || ch == '_' || ch == '-';
            if (!ok) {
                throw ControlException.invalid("transfer name contains unsupported characters");
            }
        }
        if (name.contains("..")) {
            throw ControlException.invalid("invalid transfer name");
        }
        return name;
    }

    private static File transferFile(String name) throws ControlException {
        File dir = ControlConfig.getTransfersDir();
        if (dir == null) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "transfers directory unavailable");
        }
        return new File(dir, safeTransferName(name));
    }

    public static JSONObject transferWrite(JSONObject params) throws ControlException {
        String name = safeTransferName(str(params, "name", ""));
        boolean finalize = params != null && params.optBoolean("finalize", true);
        long offset = longVal(params, "offset", 0);
        if (offset < 0) {
            throw ControlException.invalid("offset must be >= 0");
        }
        byte[] data;
        try {
            data = Base64.decode(str(params, "data", ""), Base64.DEFAULT);
        } catch (Throwable t) {
            throw ControlException.invalid("data is not valid base64");
        }
        File dir = ControlConfig.getTransfersDir();
        if (dir == null) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "transfers directory unavailable");
        }
        File part = new File(dir, name + ".part");
        if (offset + data.length > MAX_TRANSFER_BYTES) {
            throw new ControlException(ControlException.TOO_LARGE, "transfer exceeds " + MAX_TRANSFER_BYTES + " bytes");
        }
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(part, "rw");
            if (offset == 0) {
                raf.setLength(0);
            }
            if (offset > raf.length()) {
                raf.setLength(offset);
            }
            raf.seek(offset);
            raf.write(data);
            long size = raf.length();
            raf.close();
            raf = null;
            File target = new File(dir, name);
            if (finalize) {
                if (target.exists() && !target.delete()) {
                    throw new ControlException(ControlException.INTERNAL_ERROR, "cannot replace transfer " + name);
                }
                if (!part.renameTo(target)) {
                    throw new ControlException(ControlException.INTERNAL_ERROR, "cannot finalize transfer " + name);
                }
            }
            JSONObject o = new JSONObject();
            o.put("name", name);
            o.put("bytesWritten", data.length);
            o.put("offset", offset);
            o.put("size", size);
            o.put("finalized", finalize);
            return o;
        } catch (Exception e) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "transfer write failed: " + e.getMessage());
        } finally {
            closeQuietly(raf);
        }
    }

    public static JSONObject transferRead(JSONObject params) throws ControlException {
        String name = safeTransferName(str(params, "name", ""));
        boolean part = params != null && params.optBoolean("part", false);
        File dir = ControlConfig.getTransfersDir();
        if (dir == null) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "transfers directory unavailable");
        }
        File file = new File(dir, part ? name + ".part" : name);
        if (!file.isFile()) {
            throw ControlException.notFound("transfer not found: " + name);
        }
        JSONObject o = readAt(file, longVal(params, "offset", 0), intVal(params, "length", 65536));
        put(o, "name", name);
        return o;
    }

    public static JSONObject transferList(JSONObject params) throws ControlException {
        File dir = ControlConfig.getTransfersDir();
        if (dir == null) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "transfers directory unavailable");
        }
        JSONArray arr = new JSONArray();
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (!f.isFile()) {
                    continue;
                }
                JSONObject e = new JSONObject();
                try {
                    e.put("name", f.getName());
                    e.put("size", f.length());
                    e.put("mtime", f.lastModified());
                    e.put("partial", f.getName().endsWith(".part"));
                } catch (Throwable ignored) {
                }
                arr.put(e);
            }
        }
        JSONObject o = new JSONObject();
        put(o, "dir", dir.getAbsolutePath());
        put(o, "transfers", arr);
        return o;
    }

    public static JSONObject transferDelete(JSONObject params) throws ControlException {
        String name = safeTransferName(str(params, "name", ""));
        File dir = ControlConfig.getTransfersDir();
        if (dir == null) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "transfers directory unavailable");
        }
        boolean part = params != null && params.optBoolean("part", false);
        File file = new File(dir, part ? name + ".part" : name);
        JSONObject o = new JSONObject();
        put(o, "name", name);
        put(o, "deleted", file.delete());
        return o;
    }

    /** Copies an already uploaded transfer into a guest file path. */
    public static JSONObject push(JSONObject params) throws ControlException {
        String name = safeTransferName(str(params, "transfer", ""));
        File dir = ControlConfig.getTransfersDir();
        if (dir == null) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "transfers directory unavailable");
        }
        File source = new File(dir, name);
        if (!source.isFile()) {
            throw ControlException.notFound("transfer not found: " + name);
        }
        Resolved dest = resolve(params);
        if (dest.real.isDirectory()) {
            throw ControlException.invalid("destination is a directory: " + dest.virtualPath);
        }
        File parent = dest.real.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "cannot create destination parent");
        }
        File part = new File(parent, "." + dest.real.getName() + ".part");
        copyFile(source, part);
        if (dest.real.exists() && !dest.real.delete()) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            throw new ControlException(ControlException.INTERNAL_ERROR, "cannot replace " + dest.virtualPath);
        }
        if (!part.renameTo(dest.real)) {
            // Fallback: direct copy.
            copyFile(source, dest.real);
            //noinspection ResultOfMethodCallIgnored
            part.delete();
        }
        if (params != null && params.optBoolean("deleteTransfer", false)) {
            //noinspection ResultOfMethodCallIgnored
            source.delete();
        }
        JSONObject o = baseInfo(dest);
        put(o, "transfer", name);
        put(o, "bytesCopied", dest.real.length());
        put(o, "size", dest.real.length());
        return o;
    }

    /** Copies a guest file into the host transfers directory for chunked download. */
    public static JSONObject pull(JSONObject params) throws ControlException {
        Resolved src = resolve(params);
        if (!src.real.isFile()) {
            throw ControlException.notFound("file not found: " + src.virtualPath);
        }
        if (src.real.length() > MAX_TRANSFER_BYTES) {
            throw new ControlException(ControlException.TOO_LARGE, "file exceeds " + MAX_TRANSFER_BYTES + " bytes");
        }
        String name = str(params, "name", "");
        if (name.isEmpty()) {
            String base = src.real.getName().replaceAll("[^A-Za-z0-9._-]", "_");
            name = "pull-" + System.currentTimeMillis() + "-" + (base.isEmpty() ? "file" : base);
        }
        safeTransferName(name);
        File dir = ControlConfig.getTransfersDir();
        if (dir == null) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "transfers directory unavailable");
        }
        File part = new File(dir, name + ".part");
        copyFile(src.real, part);
        File target = new File(dir, name);
        //noinspection ResultOfMethodCallIgnored
        target.delete();
        if (!part.renameTo(target)) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "cannot finalize pull transfer");
        }
        JSONObject o = new JSONObject();
        put(o, "name", name);
        put(o, "size", target.length());
        put(o, "source", src.virtualPath);
        put(o, "sourceReal", src.real.getAbsolutePath());
        return o;
    }

    // ---------------------------------------------------------------------------------------
    // Zip import / export
    // ---------------------------------------------------------------------------------------

    public static JSONObject zipImport(JSONObject params) throws ControlException {
        Resolved dest = resolve(params);
        if (dest.real.exists() && !dest.real.isDirectory()) {
            throw ControlException.invalid("destination is not a directory: " + dest.virtualPath);
        }
        if (!dest.real.isDirectory() && !dest.real.mkdirs() && !dest.real.isDirectory()) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "cannot create destination directory");
        }
        File destRoot = canonical(dest.real);
        int strip = Math.max(0, Math.min(intVal(params, "stripComponents", 0), 16));
        boolean overwrite = params == null || params.optBoolean("overwrite", true);

        InputStream zipIn;
        File transfer = null;
        byte[] inline = null;
        String transferName = str(params, "transfer", "");
        if (!transferName.isEmpty()) {
            safeTransferName(transferName);
            File dir = ControlConfig.getTransfersDir();
            if (dir == null) {
                throw new ControlException(ControlException.INTERNAL_ERROR, "transfers directory unavailable");
            }
            transfer = new File(dir, transferName);
            if (!transfer.isFile()) {
                throw ControlException.notFound("transfer not found: " + transferName);
            }
            if (transfer.length() > MAX_TRANSFER_BYTES) {
                throw new ControlException(ControlException.TOO_LARGE, "zip exceeds " + MAX_TRANSFER_BYTES + " bytes");
            }
            try {
                zipIn = new FileInputStream(transfer);
            } catch (IOException e) {
                throw new ControlException(ControlException.INTERNAL_ERROR, "cannot open zip: " + e.getMessage());
            }
        } else {
            try {
                inline = Base64.decode(str(params, "data", ""), Base64.DEFAULT);
            } catch (Throwable t) {
                throw ControlException.invalid("data is not valid base64");
            }
            if (inline.length == 0) {
                throw ControlException.invalid("either 'transfer' or 'data' is required");
            }
            if (inline.length > MAX_INLINE_ZIP_BYTES) {
                throw new ControlException(ControlException.TOO_LARGE,
                        "inline zip exceeds " + MAX_INLINE_ZIP_BYTES + " bytes; upload it as a transfer first");
            }
            zipIn = new ByteArrayInputStream(inline);
        }

        int entries = 0;
        long bytes = 0;
        ZipInputStream zin = null;
        try {
            zin = new ZipInputStream(zipIn);
            ZipEntry entry;
            byte[] buf = new byte[65536];
            while ((entry = zin.getNextEntry()) != null) {
                String name = entry.getName().replace('\\', '/');
                String[] parts = splitPath(name);
                List<String> kept = new ArrayList<>();
                for (int i = strip; i < parts.length; i++) {
                    String p = parts[i];
                    if (p.isEmpty() || ".".equals(p)) {
                        continue;
                    }
                    if ("..".equals(p)) {
                        throw ControlException.invalid("zip entry contains '..': " + name);
                    }
                    kept.add(p);
                }
                if (kept.isEmpty()) {
                    zin.closeEntry();
                    continue;
                }
                File target = new File(destRoot, joinList(kept));
                File canonTarget = canonicalWithParents(target);
                if (!isWithin(destRoot, canonTarget)) {
                    throw ControlException.invalid("zip entry escapes destination: " + name);
                }
                target = canonTarget;
                if (entry.isDirectory() || name.endsWith("/")) {
                    if (!target.isDirectory() && !target.mkdirs() && !target.isDirectory()) {
                        throw new ControlException(ControlException.INTERNAL_ERROR, "mkdir failed: " + target);
                    }
                } else {
                    File parent = target.getParentFile();
                    if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
                        throw new ControlException(ControlException.INTERNAL_ERROR, "mkdir failed: " + parent);
                    }
                    if (target.exists() && !overwrite) {
                        //noinspection StatementWithEmptyBody
                        while (zin.read(buf) > 0) {
                            // drain entry
                        }
                    } else {
                        FileOutputStream out = new FileOutputStream(target);
                        try {
                            int n;
                            while ((n = zin.read(buf)) > 0) {
                                out.write(buf, 0, n);
                                bytes += n;
                            }
                        } finally {
                            out.close();
                        }
                        entries++;
                    }
                }
                zin.closeEntry();
            }
        } catch (ControlException e) {
            throw e;
        } catch (IOException e) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "zip import failed: " + e.getMessage());
        } finally {
            closeQuietly(zin);
            closeQuietly(zipIn);
        }
        JSONObject o = baseInfo(dest);
        put(o, "entries", entries);
        put(o, "bytesWritten", bytes);
        if (transfer != null) {
            put(o, "transfer", transfer.getName());
        }
        return o;
    }

    public static JSONObject zipExport(JSONObject params) throws ControlException {
        Resolved src = resolve(params);
        if (!src.real.exists()) {
            throw ControlException.notFound("not found: " + src.virtualPath);
        }
        File dir = ControlConfig.getTransfersDir();
        if (dir == null) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "transfers directory unavailable");
        }
        String name = str(params, "name", "");
        if (name.isEmpty()) {
            name = "export-" + System.currentTimeMillis() + ".zip";
        }
        safeTransferName(name);
        File part = new File(dir, name + ".part");
        File target = new File(dir, name);
        ZipOutputStream zos = null;
        int entries = 0;
        try {
            zos = new ZipOutputStream(new FileOutputStream(part));
            byte[] buf = new byte[65536];
            if (src.real.isDirectory()) {
                entries = addZipDir(zos, src.real, "", buf, 0);
            } else {
                addZipFile(zos, src.real, src.real.getName(), buf);
                entries = 1;
            }
            zos.finish();
            zos.close();
            zos = null;
            //noinspection ResultOfMethodCallIgnored
            target.delete();
            if (!part.renameTo(target)) {
                throw new ControlException(ControlException.INTERNAL_ERROR, "cannot finalize zip export");
            }
        } catch (ControlException e) {
            throw e;
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            throw new ControlException(ControlException.INTERNAL_ERROR, "zip export failed: " + e.getMessage());
        } finally {
            closeQuietly(zos);
        }
        JSONObject o = new JSONObject();
        put(o, "name", name);
        put(o, "size", target.length());
        put(o, "entries", entries);
        put(o, "source", src.virtualPath);
        put(o, "sourceReal", src.real.getAbsolutePath());
        return o;
    }

    private static int addZipDir(ZipOutputStream zos, File dir, String prefix, byte[] buf, int depth)
            throws IOException, ControlException {
        if (depth > 32) {
            return 0;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            return 0;
        }
        int entries = 0;
        for (File child : children) {
            if (isSymlink(child)) {
                continue;
            }
            String entryName = prefix.isEmpty() ? child.getName() : prefix + "/" + child.getName();
            if (child.isDirectory()) {
                entries += addZipDir(zos, child, entryName, buf, depth + 1);
            } else if (child.isFile()) {
                addZipFile(zos, child, entryName, buf);
                entries++;
            }
        }
        return entries;
    }

    private static void addZipFile(ZipOutputStream zos, File file, String entryName, byte[] buf)
            throws IOException {
        ZipEntry entry = new ZipEntry(entryName);
        entry.setTime(file.lastModified());
        zos.putNextEntry(entry);
        FileInputStream in = new FileInputStream(file);
        try {
            int n;
            while ((n = in.read(buf)) > 0) {
                zos.write(buf, 0, n);
            }
        } finally {
            in.close();
        }
        zos.closeEntry();
    }

    // ---------------------------------------------------------------------------------------
    // Watch (change polling)
    // ---------------------------------------------------------------------------------------

    public static JSONObject watch(JSONObject params) throws ControlException {
        Resolved r = resolve(params);
        if (!r.real.exists()) {
            throw ControlException.notFound("not found: " + r.virtualPath);
        }
        boolean recursive = params == null || params.optBoolean("recursive", true);
        int timeoutMs = Math.max(100, Math.min(intVal(params, "timeoutMs", 10000), 30000));
        int intervalMs = Math.max(100, Math.min(intVal(params, "intervalMs", 400), 2000));
        Map<String, String> before = snapshot(r.real, recursive);
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (true) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                JSONObject o = baseInfo(r);
                put(o, "changed", false);
                put(o, "events", new JSONArray());
                return o;
            }
            try {
                Thread.sleep(Math.min(intervalMs, remaining));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            Map<String, String> after = snapshot(r.real, recursive);
            JSONArray events = diff(before, after);
            if (events.length() > 0) {
                JSONObject o = baseInfo(r);
                put(o, "changed", true);
                put(o, "events", events);
                return o;
            }
        }
    }

    private static Map<String, String> snapshot(File root, boolean recursive) {
        Map<String, String> map = new LinkedHashMap<>();
        snapshotInto(root, "", recursive, map, 0);
        return map;
    }

    private static void snapshotInto(File dir, String prefix, boolean recursive,
                                     Map<String, String> out, int depth) {
        if (out.size() >= 20000 || depth > 32) {
            return;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            String rel = prefix.isEmpty() ? child.getName() : prefix + "/" + child.getName();
            String sig = (child.isDirectory() ? "d" : "f") + ":" + child.length() + ":" + child.lastModified();
            out.put(rel, sig);
            if (recursive && child.isDirectory() && !isSymlink(child)) {
                snapshotInto(child, rel, true, out, depth + 1);
            }
        }
    }

    private static JSONArray diff(Map<String, String> before, Map<String, String> after) {
        JSONArray events = new JSONArray();
        for (Map.Entry<String, String> e : after.entrySet()) {
            String old = before.get(e.getKey());
            if (old == null) {
                events.put(event(e.getKey(), "created"));
            } else if (!old.equals(e.getValue())) {
                events.put(event(e.getKey(), "modified"));
            }
            if (events.length() >= 200) {
                return events;
            }
        }
        for (String key : before.keySet()) {
            if (!after.containsKey(key)) {
                events.put(event(key, "deleted"));
                if (events.length() >= 200) {
                    return events;
                }
            }
        }
        return events;
    }

    private static JSONObject event(String path, String change) {
        JSONObject e = new JSONObject();
        try {
            e.put("path", path);
            e.put("change", change);
        } catch (Throwable ignored) {
        }
        return e;
    }

    // ---------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------

    private static String joinList(List<String> parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(p);
        }
        return sb.toString();
    }

    private static void copyFile(File src, File dst) throws ControlException {
        FileInputStream in = null;
        FileOutputStream out = null;
        try {
            in = new FileInputStream(src);
            out = new FileOutputStream(dst);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
        } catch (IOException e) {
            throw new ControlException(ControlException.INTERNAL_ERROR, "copy failed: " + e.getMessage());
        } finally {
            closeQuietly(in);
            closeQuietly(out);
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void put(JSONObject o, String key, Object value) {
        try {
            o.put(key, value);
        } catch (Throwable ignored) {
        }
    }

    private static String str(JSONObject o, String key, String def) {
        if (o == null || !o.has(key) || o.isNull(key)) {
            return def;
        }
        Object v = o.opt(key);
        return v == null ? def : String.valueOf(v);
    }

    private static int intVal(JSONObject o, String key, int def) {
        if (o == null || !o.has(key) || o.isNull(key)) {
            return def;
        }
        Object v = o.opt(key);
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (Throwable t) {
            return def;
        }
    }

    private static long longVal(JSONObject o, String key, long def) {
        if (o == null || !o.has(key) || o.isNull(key)) {
            return def;
        }
        Object v = o.opt(key);
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        try {
            String s = String.valueOf(v).trim();
            if (s.startsWith("0x") || s.startsWith("0X")) {
                return new BigInteger(s.substring(2), 16).longValue();
            }
            return new BigInteger(s).longValue();
        } catch (Throwable t) {
            return def;
        }
    }

    static String scopeList() {
        return String.format(Locale.US, "%s", java.util.Arrays.toString(SCOPES));
    }
}
