package top.niunaijun.blackbox.fake.service;

import android.content.Context;
import android.os.IBinder;
import android.os.IInterface;

import java.lang.reflect.Method;

import black.android.content.BRIClipboardStub;
import black.android.os.BRServiceManager;
import top.niunaijun.blackbox.fake.hook.BinderInvocationStub;
import top.niunaijun.blackbox.utils.MethodParameterUtils;

/**
 * Routes guest clipboard calls through the host package name.
 *
 * Guest processes run under the host app's uid, but framework clipboard calls pass the guest's
 * op package name. Android's ClipboardService rejects that pair with
 * "Calling uid <host> does not own package <guest>", which crashes TextViews as soon as they
 * touch the clipboard (for example on a login text field). Rewriting the package argument to the
 * host package keeps the real system clipboard working for guest apps.
 */
public class IClipboardProxy extends BinderInvocationStub {
    private static final String SERVICE_NAME = Context.CLIPBOARD_SERVICE;

    public IClipboardProxy() {
        super(BRServiceManager.get().getService(SERVICE_NAME));
    }

    @Override
    protected Object getWho() {
        IBinder service = BRServiceManager.get().getService(SERVICE_NAME);
        if (service == null) {
            return null;
        }
        IInterface clipboard = BRIClipboardStub.get().asInterface(service);
        return clipboard != null ? clipboard : service;
    }

    @Override
    protected void inject(Object baseInvocation, Object proxyInvocation) {
        replaceSystemService(SERVICE_NAME);
    }

    @Override
    public boolean isBadEnv() {
        return false;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        MethodParameterUtils.replaceAllAppPkg(args);
        return super.invoke(proxy, method, args);
    }
}
