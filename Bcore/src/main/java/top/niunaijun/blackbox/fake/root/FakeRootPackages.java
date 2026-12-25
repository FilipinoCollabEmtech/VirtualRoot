package top.niunaijun.blackbox.fake.root;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;

import java.util.ArrayList;
import java.util.List;

/**
 * Synthetic PackageInfo/ApplicationInfo objects for well known root manager / root cloak apps so
 * root-detection libraries inside guest processes observe a "rooted" device when fake root is on.
 */
public final class FakeRootPackages {
    private static final String[] PACKAGES = FakeRootArtifacts.getRootPackages();

    private FakeRootPackages() {
    }

    private static int indexOf(String packageName) {
        if (packageName == null) {
            return -1;
        }
        for (int i = 0; i < PACKAGES.length; i++) {
            if (PACKAGES[i].equals(packageName)) {
                return i;
            }
        }
        return -1;
    }

    public static boolean isFakeRootPackage(String packageName) {
        return indexOf(packageName) >= 0;
    }

    public static int getFakeUid(String packageName) {
        int index = indexOf(packageName);
        return 10000 + (index < 0 ? 0 : index);
    }

    public static ApplicationInfo createApplicationInfo(String packageName) {
        if (!isFakeRootPackage(packageName)) {
            return null;
        }
        ApplicationInfo info = new ApplicationInfo();
        info.packageName = packageName;
        info.name = packageName;
        info.uid = getFakeUid(packageName);
        info.enabled = true;
        info.flags = ApplicationInfo.FLAG_SYSTEM;
        info.sourceDir = "/system/app/" + packageName + "/base.apk";
        info.publicSourceDir = info.sourceDir;
        info.dataDir = "/data/data/" + packageName;
        info.nativeLibraryDir = "/system/lib64";
        return info;
    }

    public static PackageInfo createPackageInfo(String packageName, int flags) {
        if (!isFakeRootPackage(packageName)) {
            return null;
        }
        PackageInfo info = new PackageInfo();
        info.packageName = packageName;
        info.versionName = "1.0";
        info.versionCode = 1;
        long now = System.currentTimeMillis();
        info.firstInstallTime = now - 86400000L;
        info.lastUpdateTime = now - 86400000L;
        info.applicationInfo = createApplicationInfo(packageName);
        if ((flags & PackageManager.GET_PERMISSIONS) != 0) {
            info.requestedPermissions = new String[0];
            info.requestedPermissionsFlags = new int[0];
        }
        return info;
    }

    public static List<PackageInfo> appendPackages(List<PackageInfo> source, int flags) {
        List<PackageInfo> result = source == null ? new ArrayList<>() : new ArrayList<>(source);
        for (String packageName : PACKAGES) {
            boolean present = false;
            for (PackageInfo existing : result) {
                if (existing != null && packageName.equals(existing.packageName)) {
                    present = true;
                    break;
                }
            }
            if (!present) {
                result.add(createPackageInfo(packageName, flags));
            }
        }
        return result;
    }

    public static List<ApplicationInfo> appendApplications(List<ApplicationInfo> source) {
        List<ApplicationInfo> result = source == null ? new ArrayList<>() : new ArrayList<>(source);
        for (String packageName : PACKAGES) {
            boolean present = false;
            for (ApplicationInfo existing : result) {
                if (existing != null && packageName.equals(existing.packageName)) {
                    present = true;
                    break;
                }
            }
            if (!present) {
                result.add(createApplicationInfo(packageName));
            }
        }
        return result;
    }
}
