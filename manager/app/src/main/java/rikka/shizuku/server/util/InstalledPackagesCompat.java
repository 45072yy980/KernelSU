package rikka.shizuku.server.util;

import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.ServiceManager;
import android.util.Log;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;

/**
 * Android 17 的已安装应用列表兼容层。
 *
 * <p>{@code dev.rikka.hidden:compat} 4.4.0 里的 {@code getInstalledPackagesNoThrow}
 * 在 Android 17 上拿不到结果：{@code IPackageManager.getInstalledPackages} 的
 * 返回类型/签名变了，库里的反射直接失败并返回空表。表现就是授权面板「应用授权 (0/0)」、
 * 提示「暂无声明 Shizuku 权限的应用」—— 但权限本身是通的（已授权的应用照样能连）。
 *
 * <p>这里按「先走系统 PackageManager、再退回 IPackageManager 反射」的顺序重试，
 * 并对 {@code ParceledListSlice} 做解包。任何一步失败都退回空表而不是抛异常，
 * 保持和原库一致的「不炸服务」语义。
 *
 * <p>移植自 thedjchi/Shizuku 的 {@code InstalledPackagesCompat}，去掉了对
 * {@code rikka.hidden.compat.Services} 内部字段的依赖（我们用的是同一个库，
 * 但不想依赖它的私有字段名）。
 */
public final class InstalledPackagesCompat {

    private static final String TAG = "ShizukuInstalledPkgs";
    private static final int ANDROID_13 = 33;
    private static final String PARCELED_LIST_SLICE = "android.content.pm.ParceledListSlice";

    private InstalledPackagesCompat() {
    }

    public static List<PackageInfo> getInstalledPackagesNoThrow(long flags, int userId) {
        try {
            List<PackageInfo> packages = getInstalledPackages(flags, userId);
            return packages == null ? Collections.emptyList() : packages;
        } catch (Throwable e) {
            Log.w(TAG, "getInstalledPackages failed", e);
            return Collections.emptyList();
        }
    }

    @SuppressWarnings("unchecked")
    public static List<PackageInfo> getInstalledPackages(long flags, int userId)
            throws ReflectiveOperationException {
        // 1) 走应用侧 PackageManager：Android 17 上这条路通常还在。
        try {
            Object contextPackageManager = getContextPackageManager();
            if (contextPackageManager != null) {
                Method method = contextPackageManager.getClass()
                        .getMethod("getInstalledPackagesAsUser", int.class, int.class);
                Object result = invoke(method, contextPackageManager, (int) flags, userId);
                if (result instanceof List) {
                    return (List<PackageInfo>) result;
                }
            }
        } catch (NoSuchMethodException ignored) {
            // 老系统没有这个方法，继续走下面的隐藏 API。
        } catch (Exception e) {
            Log.d(TAG, "getInstalledPackagesAsUser failed, falling back to hidden API", e);
        }

        // 2) 直接反射 IPackageManager。
        Object packageManager = getPackageManager();
        Method method;
        if (Build.VERSION.SDK_INT >= ANDROID_13) {
            method = packageManager.getClass().getMethod("getInstalledPackages", long.class, int.class);
        } else {
            method = packageManager.getClass().getMethod("getInstalledPackages", int.class, int.class);
        }
        Object result = Build.VERSION.SDK_INT >= ANDROID_13
                ? invoke(method, packageManager, flags, userId)
                : invoke(method, packageManager, (int) flags, userId);
        return unwrap(result);
    }

    /** 解包 {@code ParceledListSlice} / 新版本里的 {@code PackageInfoList}。 */
    @SuppressWarnings("unchecked")
    private static List<PackageInfo> unwrap(Object result) throws ReflectiveOperationException {
        if (result == null) {
            return Collections.emptyList();
        }
        if (result instanceof List) {
            return (List<PackageInfo>) result;
        }
        String resultClassName = result.getClass().getName();
        if (resultClassName.startsWith(PARCELED_LIST_SLICE)
                || resultClassName.contains("PackageInfoList")) {
            Object list = result.getClass().getMethod("getList").invoke(result);
            return list == null ? Collections.emptyList() : (List<PackageInfo>) list;
        }
        throw new IllegalStateException(
                "Unsupported getInstalledPackages return type: " + resultClassName);
    }

    private static Object getPackageManager() throws ReflectiveOperationException {
        IBinder binder = ServiceManager.getService("package");
        if (binder == null) {
            throw new IllegalStateException("package service is not available");
        }
        Class<?> stubClass = Class.forName("android.content.pm.IPackageManager$Stub");
        return stubClass.getDeclaredMethod("asInterface", IBinder.class).invoke(null, binder);
    }

    /** 服务进程里拿一个可用的 PackageManager；拿不到返回 null 交给调用方退回。 */
    private static Object getContextPackageManager() {
        try {
            Class<?> activityThreadClass = Class.forName("android.app.ActivityThread");
            Object activityThread = activityThreadClass.getMethod("currentActivityThread")
                    .invoke(null);
            if (activityThread != null) {
                Object application = activityThreadClass.getMethod("getApplication")
                        .invoke(activityThread);
                if (application != null) {
                    return application.getClass().getMethod("getPackageManager")
                            .invoke(application);
                }
            }
            activityThread = activityThreadClass.getMethod("systemMain").invoke(null);
            Object systemContext = activityThreadClass.getMethod("getSystemContext")
                    .invoke(activityThread);
            return systemContext.getClass().getMethod("getPackageManager").invoke(systemContext);
        } catch (Throwable e) {
            Log.d(TAG, "context PackageManager unavailable", e);
            return null;
        }
    }

    private static Object invoke(Method method, Object receiver, Object... args)
            throws ReflectiveOperationException {
        try {
            return method.invoke(receiver, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof ReflectiveOperationException) {
                throw (ReflectiveOperationException) cause;
            }
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw e;
        }
    }
}
