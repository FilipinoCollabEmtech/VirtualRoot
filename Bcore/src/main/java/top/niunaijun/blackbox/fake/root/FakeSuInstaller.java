package top.niunaijun.blackbox.fake.root;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.utils.Slog;

/**
 * Extracts the fake-root shell helper from assets into the host app's files directory so that
 * child processes spawned by guest apps can execute it with {@code /system/bin/sh}.
 */
public final class FakeSuInstaller {
    private static final String TAG = "FakeSuInstaller";
    private static final String ASSET_PATH = "fakeroot/fake_root.sh";
    private static final String DIR_NAME = "fakeroot";
    private static final String SCRIPT_NAME = "fake_root.sh";
    private static final String BIN_DIR_NAME = "bin";
    private static final String[] BIN_WRAPPERS = new String[]{
            "id", "whoami", "su", "which", "getprop", "magisk", "magiskhide"
    };

    private static final Object LOCK = new Object();
    private static volatile String sScriptPath;

    private FakeSuInstaller() {
    }

    public static String getHelperScriptPath() {
        String path = sScriptPath;
        if (path != null) {
            return path;
        }
        synchronized (LOCK) {
            if (sScriptPath == null) {
                Context context = BlackBoxCore.getContext();
                File dir = new File(context.getFilesDir(), DIR_NAME);
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                sScriptPath = new File(dir, SCRIPT_NAME).getAbsolutePath();
            }
            return sScriptPath;
        }
    }

    public static void install() {
        synchronized (LOCK) {
            Context context = BlackBoxCore.getContext();
            File script = new File(getHelperScriptPath());
            try {
                File parent = script.getParentFile();
                if (parent != null && !parent.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    parent.mkdirs();
                }
                byte[] data = readAsset(context);
                if (data == null) {
                    return;
                }
                if (script.isFile() && script.length() == data.length && contentEquals(script, data)) {
                    // Already up to date.
                } else {
                    writeAtomically(script, data);
                }
                //noinspection ResultOfMethodCallIgnored
                script.setReadable(true, false);
                //noinspection ResultOfMethodCallIgnored
                script.setExecutable(true, false);
                installBinWrappers(context, script);
            } catch (Throwable t) {
                Slog.w(TAG, "Unable to install fake su helper script", t);
            }
        }
    }

    /**
     * Creates small executable wrappers (id, whoami, su, ...) next to the helper script. The
     * native exec hook prepends this directory to PATH for child processes, so shell one-liners
     * such as {@code sh -c "id; whoami"} also see the fake root identity.
     */
    private static void installBinWrappers(Context context, File script) {
        File binDir = new File(script.getParentFile(), BIN_DIR_NAME);
        if (!binDir.isDirectory() && !binDir.mkdirs()) {
            return;
        }
        String helperPath = script.getAbsolutePath();
        for (String name : BIN_WRAPPERS) {
            String content = "#!/system/bin/sh\nexec /system/bin/sh \""
                    + helperPath + "\" " + name + " \"$@\"\n";
            writeWrapper(new File(binDir, name), content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    private static void writeWrapper(File file, byte[] data) {
        try {
            if (file.isFile() && contentEquals(file, data)) {
                // Make sure permissions survive a restored backup.
                //noinspection ResultOfMethodCallIgnored
                file.setReadable(true, false);
                //noinspection ResultOfMethodCallIgnored
                file.setExecutable(true, false);
                return;
            }
            writeAtomically(file, data);
            //noinspection ResultOfMethodCallIgnored
            file.setReadable(true, false);
            //noinspection ResultOfMethodCallIgnored
            file.setExecutable(true, false);
        } catch (Throwable t) {
            Slog.w(TAG, "Unable to write fake bin wrapper " + file.getName(), t);
        }
    }

    private static byte[] readAsset(Context context) {
        InputStream in = null;
        try {
            in = context.getAssets().open(ASSET_PATH);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        } catch (Throwable t) {
            Slog.w(TAG, "Unable to read " + ASSET_PATH + " from assets", t);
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

    private static boolean contentEquals(File file, byte[] data) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(file);
            byte[] existing = new byte[data.length];
            int offset = 0;
            while (offset < existing.length) {
                int read = in.read(existing, offset, existing.length - offset);
                if (read < 0) {
                    return false;
                }
                offset += read;
            }
            if (in.read() != -1) {
                return false;
            }
            for (int i = 0; i < data.length; i++) {
                if (existing[i] != data[i]) {
                    return false;
                }
            }
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void writeAtomically(File script, byte[] data) throws Exception {
        File dir = script.getParentFile();
        // Use a per-process temporary file so concurrent guest processes extracting the helper do
        // not clobber each other's partial writes.
        File tmp = new File(dir, script.getName() + "." + android.os.Process.myPid() + ".tmp");
        FileOutputStream fos = new FileOutputStream(tmp);
        try {
            fos.write(data);
            fos.flush();
        } finally {
            fos.close();
        }
        // rename(2) atomically replaces an existing destination on Android/Linux, so there is no
        // window where the helper script is missing while another guest process executes it.
        if (!tmp.renameTo(script)) {
            FileOutputStream direct = new FileOutputStream(script);
            try {
                direct.write(data);
                direct.flush();
            } finally {
                direct.close();
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }
}
