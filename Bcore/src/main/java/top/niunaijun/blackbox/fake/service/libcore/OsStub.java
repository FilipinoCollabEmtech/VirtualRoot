package top.niunaijun.blackbox.fake.service.libcore;

import android.os.Process;
import android.system.OsConstants;
import android.system.StructStat;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import black.libcore.io.BRLibcore;
import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.core.IOCore;
import top.niunaijun.blackbox.entity.AppConfig;
import top.niunaijun.blackbox.fake.hook.ClassInvocationStub;
import top.niunaijun.blackbox.fake.hook.MethodHook;
import top.niunaijun.blackbox.fake.hook.ProxyMethod;
import top.niunaijun.blackbox.fake.root.FakeRootArtifacts;
import top.niunaijun.blackbox.fake.root.FakeRootManager;
import top.niunaijun.blackbox.utils.Reflector;


public class OsStub extends ClassInvocationStub {
    public static final String TAG = "OsStub";
    private Object mBase;

    public OsStub() {
        mBase = BRLibcore.get().os();
    }

    @Override
    protected Object getWho() {
        return mBase;
    }

    @Override
    protected void inject(Object baseInvocation, Object proxyInvocation) {
        BRLibcore.get()._set_os(proxyInvocation);
    }

    @Override
    protected void onBindMethod() {
    }

    @Override
    public boolean isBadEnv() {
        return BRLibcore.get().os() != getProxyInvocation();
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                if (args[i] == null)
                    continue;
                if (args[i] instanceof String && ((String) args[i]).startsWith("/")) {
                    String orig = (String) args[i];
                    args[i] = IOCore.get().redirectPath(orig);



                }
            }
        }
        return super.invoke(proxy, method, args);
    }

    private static String stringArg(Object[] args, int index) {
        if (args == null || args.length <= index || !(args[index] instanceof String)) {
            return null;
        }
        return (String) args[index];
    }

    private static Object invokeUnwrapped(Object who, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(who, args);
        } catch (InvocationTargetException e) {
            throw e.getCause() != null ? e.getCause() : e;
        }
    }

    private static StructStat createFakeRootFileStat(boolean directory) {
        long now = System.currentTimeMillis() / 1000L;
        int mode = (directory ? OsConstants.S_IFDIR : OsConstants.S_IFREG) | 0755;
        long nlink = directory ? 2L : 1L;
        long size = directory ? 4096L : 1024L;
        // st_dev, st_ino, st_mode, st_nlink, st_uid, st_gid, st_rdev, st_size,
        // st_atime, st_mtime, st_ctime, st_blksize, st_blocks
        return new StructStat(0L, 0L, mode, nlink, 0, 0, 0L, size, now, now, now, 4096L, 8L);
    }

    @ProxyMethod("getuid")
    public static class getuid extends MethodHook {

        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            int callUid = (int) method.invoke(who, args);
            return getFakeUid(callUid);
        }
    }

    @ProxyMethod("geteuid")
    public static class geteuid extends MethodHook {

        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            if (FakeRootManager.isEnabled()) {
                return 0;
            }
            return method.invoke(who, args);
        }
    }

    @ProxyMethod("getgid")
    public static class getgid extends MethodHook {

        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            if (FakeRootManager.isEnabled()) {
                return 0;
            }
            return method.invoke(who, args);
        }
    }

    @ProxyMethod("getegid")
    public static class getegid extends MethodHook {

        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            if (FakeRootManager.isEnabled()) {
                return 0;
            }
            return method.invoke(who, args);
        }
    }

    @ProxyMethod("access")
    public static class access extends MethodHook {

        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            String path = stringArg(args, 0);
            if (FakeRootManager.isEnabled() && FakeRootArtifacts.isRootArtifactPath(path)) {
                return true;
            }
            return invokeUnwrapped(who, method, args);
        }
    }

    @ProxyMethod("stat")
    public static class stat extends MethodHook {

        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            String path = stringArg(args, 0);
            if (FakeRootManager.isEnabled() && FakeRootArtifacts.isRootArtifactPath(path)) {
                return createFakeRootFileStat(FakeRootArtifacts.isRootArtifactDirectory(path));
            }
            Object invoke = null;
            try {
                invoke = method.invoke(who, args);
            } catch (Throwable e) {
                throw e.getCause() != null ? e.getCause() : e;
            }
            Reflector.with(invoke).field("st_uid").set(getFakeUid(-1));
            return invoke;
        }
    }

    @ProxyMethod("lstat")
    public static class lstat extends MethodHook {

        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            String path = stringArg(args, 0);
            if (FakeRootManager.isEnabled() && FakeRootArtifacts.isRootArtifactPath(path)) {
                return createFakeRootFileStat(FakeRootArtifacts.isRootArtifactDirectory(path));
            }
            Object invoke = invokeUnwrapped(who, method, args);
            if (FakeRootManager.isEnabled()) {
                try {
                    Reflector.with(invoke).field("st_uid").set(0);
                } catch (Throwable ignored) {
                }
            }
            return invoke;
        }
    }

    private static int getFakeUid(int callUid) {
        if (FakeRootManager.isEnabled()) {
            return 0;
        }
        if (callUid > 0 && callUid <= Process.FIRST_APPLICATION_UID)
            return callUid;

        AppConfig appConfig = BlackBoxCore.getAppConfig();
        if (appConfig != null && appConfig.buid > 0) {
            return appConfig.buid;
        }

        if (BActivityThread.isThreadInit() && BActivityThread.currentActivityThread().isInit()) {
            return BActivityThread.getBAppId();
        } else {
            return BlackBoxCore.getHostUid();
        }
    }
}
