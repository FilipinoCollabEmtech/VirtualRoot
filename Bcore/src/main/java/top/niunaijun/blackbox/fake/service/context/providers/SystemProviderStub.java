package top.niunaijun.blackbox.fake.service.context.providers;

import android.os.IInterface;
import android.os.Bundle;
import android.provider.Settings;

import java.lang.reflect.Method;

import black.android.content.BRAttributionSource;
import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.fake.device.DeviceSpoofManager;
import top.niunaijun.blackbox.fake.hook.ClassInvocationStub;
import top.niunaijun.blackbox.utils.compat.ContextCompat;


public class SystemProviderStub extends ClassInvocationStub implements BContentProvider {
    private IInterface mBase;
    private String mAppPkg;
    private boolean mSettingsProvider;

    @Override
    public IInterface wrapper(IInterface contentProviderProxy, String appPkg) {
        return wrapper(contentProviderProxy, appPkg, false);
    }

    public IInterface wrapper(IInterface contentProviderProxy, String appPkg, boolean settingsProvider) {
        mBase = contentProviderProxy;
        mAppPkg = appPkg;
        mSettingsProvider = settingsProvider;
        injectHook();
        return (IInterface) getProxyInvocation();
    }

    @Override
    protected Object getWho() {
        return mBase;
    }

    @Override
    protected void inject(Object baseInvocation, Object proxyInvocation) {

    }

    @Override
    protected void onBindMethod() {

    }

    @Override
    public boolean isBadEnv() {
        return false;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        if ("asBinder".equals(method.getName())) {
            return method.invoke(mBase, args);
        }
        
        String methodName = method.getName();

        // System providers run in the real system_server and validate that the calling package
        // belongs to Binder.getCallingUid() (the host app's uid inside a guest process).
        // Present the host package instead of the guest package for every provider operation,
        // including call(), otherwise SettingsProvider/AppOps reject the request with
        // "Package <guest> does not belong to <host uid>".
        rewriteCallerIdentity(args);

        if ("call".equals(methodName)) {
            if (mSettingsProvider && isSecureAndroidIdRead(args)) {
                Bundle result;
                try {
                    Object providerResult = method.invoke(mBase, args);
                    result = providerResult instanceof Bundle ? (Bundle) providerResult : new Bundle();
                } catch (Exception e) {
                    result = new Bundle();
                }
                result.putString("value", DeviceSpoofManager.getAndroidIdForCurrentUser());
                return result;
            }
            return method.invoke(mBase, args);
        }
        return method.invoke(mBase, args);
    }

    private void rewriteCallerIdentity(Object[] args) {
        if (args == null || args.length == 0) {
            return;
        }
        String hostPkg = BlackBoxCore.getHostPkg();
        int hostUid = BlackBoxCore.getHostUid();
        if (hostPkg == null || hostPkg.isEmpty()) {
            return;
        }
        // Android 5-11: the first IContentProvider argument is the calling package string.
        if (args[0] instanceof String) {
            args[0] = hostPkg;
        }
        // Android 11+: an AttributionSource may be passed as well; keep its package and uid
        // consistent with the real binder caller (the host app).
        Class<?> attributionSourceClass = BRAttributionSource.getRealClass();
        if (attributionSourceClass == null) {
            return;
        }
        for (Object arg : args) {
            if (arg != null && arg.getClass().getName().equals(attributionSourceClass.getName())) {
                ContextCompat.fixAttributionSourceState(arg, hostPkg, hostUid);
            }
        }
    }

    private boolean isSecureAndroidIdRead(Object[] args) {
        if (args == null) {
            return false;
        }
        boolean secureRead = false;
        boolean androidIdRead = false;
        for (Object arg : args) {
            if (!(arg instanceof String)) {
                continue;
            }
            String value = (String) arg;
            secureRead |= "GET_secure".equals(value);
            androidIdRead |= Settings.Secure.ANDROID_ID.equalsIgnoreCase(value);
        }
        return secureRead && androidIdRead;
    }
}
