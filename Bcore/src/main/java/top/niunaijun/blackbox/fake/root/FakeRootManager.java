package top.niunaijun.blackbox.fake.root;

import android.content.Context;
import android.content.SharedPreferences;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.NativeCore;
import top.niunaijun.blackbox.utils.Slog;

/**
 * Per-user configuration and process-level activation for fake root.
 *
 * <p>The setting is written by the host UI process and read by every guest process when its
 * Application is bound. Guest processes never read the SharedPreferences at hook time: the value
 * is latched into {@link #sProcessEnabled} once, so hook checks stay cheap.</p>
 */
public final class FakeRootManager {
    private static final String TAG = "FakeRootManager";
    private static final String PREFS_NAME = "VirtualRootFakeRoot";
    private static final String KEY_ENABLED = "fake_root_enabled_";

    public static final boolean DEFAULT_ENABLED = true;

    private static volatile boolean sProcessApplied = false;
    private static volatile boolean sProcessEnabled = false;
    private static volatile long sAppliedAtMillis = 0L;

    private FakeRootManager() {
    }

    @SuppressWarnings("deprecation")
    private static SharedPreferences prefs() {
        return BlackBoxCore.getContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE | Context.MODE_MULTI_PROCESS);
    }

    public static boolean isEnabledForUser(int userId) {
        try {
            return prefs().getBoolean(KEY_ENABLED + userId, DEFAULT_ENABLED);
        } catch (Throwable t) {
            return DEFAULT_ENABLED;
        }
    }

    public static void setEnabledForUser(int userId, boolean enabled) {
        try {
            prefs().edit().putBoolean(KEY_ENABLED + userId, enabled).commit();
        } catch (Throwable t) {
            Slog.w(TAG, "Unable to persist fake root setting for user " + userId, t);
        }
    }

    /**
     * True only inside a guest process whose fake-root state has been applied to the current user.
     */
    public static boolean isEnabled() {
        return sProcessEnabled;
    }

    public static boolean isApplied() {
        return sProcessApplied;
    }

    public static long getAppliedAtMillis() {
        return sAppliedAtMillis;
    }

    /**
     * Applies the persisted fake-root configuration to the current (guest) process. Called from
     * {@code BActivityThread.handleBindApplication} before the guest Application is created.
     */
    public static void applyToCurrentProcess(int userId) {
        boolean enabled = isEnabledForUser(userId);
        sProcessEnabled = enabled;
        sProcessApplied = true;
        sAppliedAtMillis = System.currentTimeMillis();

        String helperScriptPath = null;
        try {
            if (enabled) {
                FakeSuInstaller.install();
                helperScriptPath = FakeSuInstaller.getHelperScriptPath();
                FakeRootArtifacts.applyBuildSpoof();
            }
            NativeCore.setFakeRootEnabled(enabled, helperScriptPath);
        } catch (Throwable t) {
            Slog.w(TAG, "Failed to apply fake root for user " + userId, t);
        }
        try {
            top.niunaijun.blackbox.fake.debug.VirtualRootDebugAgent.startIfNeeded();
        } catch (Throwable t) {
            Slog.w(TAG, "Unable to start debug agent", t);
        }
        Slog.d(TAG, "Fake root " + (enabled ? "enabled" : "disabled") + " for user " + userId);
    }
}
