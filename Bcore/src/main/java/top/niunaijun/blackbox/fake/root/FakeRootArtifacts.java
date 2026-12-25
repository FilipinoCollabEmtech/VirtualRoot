package top.niunaijun.blackbox.fake.root;

import android.text.TextUtils;

import top.niunaijun.blackbox.fake.device.DeviceBuildSpoofer;

/**
 * Root artifacts that guest processes pretend to see when fake root is enabled.
 *
 * <p>The path list is mirrored in {@code Bcore/src/main/cpp/Hook/FakeRootHook.cpp}.
 * Keep both lists in sync.</p>
 */
public final class FakeRootArtifacts {
    private static final String[] ROOT_PATHS = new String[]{
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/su/bin/su",
            "/system/sbin/su",
            "/vendor/bin/su",
            "/system/bin/.ext/.su",
            "/system/usr/we-need-root/su-backup",
            "/system/xbin/daemonsu",
            "/system/bin/daemonsu",
            "/system/xbin/sugote",
            "/system/xbin/sugote-mksh",
            "/system/bin/sugote-mksh",
            "/system/xbin/mu",
            "/system/bin/supersu",
            "/system/xbin/supersu",
            "/data/local/su",
            "/data/local/bin/su",
            "/data/local/xbin/su",
            "/system/sd/xbin/su",
            "/system/bin/failsafe/su",
            "/system/app/Superuser.apk",
            "/system/app/SuperSU.apk",
            "/system/app/SuperSU/SuperSU.apk",
            "/system/app/Superuser/Superuser.apk",
            "/system/app/Kinguser.apk",
            "/system/app/Magisk.apk",
            "/system/etc/init.d/99SuperSUDaemon",
            "/system/etc/.installed_su_daemon",
            "/system/bin/magisk",
            "/system/xbin/magisk",
            "/sbin/magisk",
            "/sbin/.magisk",
            "/cache/.disable_magisk",
            "/cache/magisk.log",
            "/init.magisk.rc",
            "/data/adb/magisk",
            "/data/adb/magisk.img",
            "/data/adb/magisk.db",
            "/data/adb/modules",
            "/data/adb/su",
            "/data/adb/su/su",
            "/data/adb/su/bin/su",
            "/data/data/com.topjohnwu.magisk",
            "/data/data/eu.chainfire.supersu",
            "/data/data/com.noshufou.android.su",
    };

    /**
     * Subset of {@link #ROOT_PATHS} that are directories. Mirrored in FakeRootHook.cpp.
     */
    private static final String[] ROOT_DIRECTORIES = new String[]{
            "/sbin/.magisk",
            "/data/adb/magisk",
            "/data/adb/modules",
            "/data/adb/su",
            "/data/data/com.topjohnwu.magisk",
            "/data/data/eu.chainfire.supersu",
            "/data/data/com.noshufou.android.su",
    };

    private static final String[] ROOT_PACKAGES = new String[]{
            "com.topjohnwu.magisk",
            "com.noshufou.android.su",
            "com.noshufou.android.su.elite",
            "eu.chainfire.supersu",
            "com.koushikdutta.superuser",
            "com.thirdparty.superuser",
            "com.yellowes.su",
            "com.kingroot.kinguser",
            "com.kingo.root",
            "com.smedialink.oneclickroot",
            "com.zhiqupk.root.global",
            "com.alephzain.framaroot",
            "com.kingouser.com",
            "com.dianxinos.superuser",
            "me.weishu.kernelsu",
            "me.phh.superuser",
            "com.koushikdutta.rommanager",
            "com.koushikdutta.rommanager.license",
            "com.dimonvideo.luckypatcher",
            "com.chelpus.lackypatch",
            "com.chelpus.rootlets",
            "com.ramdroid.appquarantine",
            "com.ramdroid.appquarantinepro",
            "com.devadvance.rootcloak",
            "com.devadvance.rootcloakplus",
            "com.formyhm.hideroot",
            "com.formyhm.hiderootPremium",
            "com.amphoras.hidemyroot",
            "com.amphoras.hidemyrootadfree",
            "com.zachspong.temprootremovejb",
    };

    public static final String PROP_DEBUGGABLE = "ro.debuggable";
    public static final String PROP_SECURE = "ro.secure";

    private FakeRootArtifacts() {
    }

    public static boolean isRootArtifactPath(String path) {
        if (TextUtils.isEmpty(path)) {
            return false;
        }
        for (String rootPath : ROOT_PATHS) {
            if (rootPath.equals(path)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isRootArtifactDirectory(String path) {
        if (TextUtils.isEmpty(path)) {
            return false;
        }
        for (String rootDir : ROOT_DIRECTORIES) {
            if (rootDir.equals(path)) {
                return true;
            }
        }
        return false;
    }

    public static String[] getRootPaths() {
        return ROOT_PATHS.clone();
    }

    public static String[] getRootDirectories() {
        return ROOT_DIRECTORIES.clone();
    }

    public static boolean isRootPackage(String packageName) {
        if (TextUtils.isEmpty(packageName)) {
            return false;
        }
        for (String rootPackage : ROOT_PACKAGES) {
            if (rootPackage.equals(packageName)) {
                return true;
            }
        }
        return false;
    }

    public static String[] getRootPackages() {
        return ROOT_PACKAGES.clone();
    }

    /**
     * Spoof the Build fields root checkers look at. Must run in the guest process right before
     * the guest Application is created.
     */
    public static void applyBuildSpoof() {
        DeviceBuildSpoofer.setStaticStringField("TAGS", "test-keys");
        DeviceBuildSpoofer.setStaticStringField("TYPE", "userdebug");
    }
}
