package rikka.shizuku.server.util;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.util.Log;

import java.lang.reflect.Method;

import rikka.hidden.compat.PackageManagerApis;
import rikka.hidden.compat.PermissionManagerApis;

/**
 * Android 17 的权限/包名 AIDL 兼容层。
 *
 * <p>Android 17 给 {@code IPermissionManager} 的这几个方法加了参数（{@code deviceId}，
 * {@code revokeRuntimePermission} 还多了一个 {@code reason}），而 {@code dev.rikka.hidden:compat}
 * 4.4.0 里写死的反射签名对不上，运行时会抛 {@link NoSuchMethodError}。表现就是：授权面板
 * 空白、{@code grant WRITE_SECURE_SETTINGS} 静默失败、{@code checkPermission} 一律返回拒绝。
 *
 * <p>做法是「先走库，抛了再自己反射」：老系统上行为完全不变，只有新签名出现时才切到
 * 按参数个数挑选的重载。所有方法都缓存 {@link Method}，热路径只有一次 invoke。
 *
 * <p>移植自 thedjchi/Shizuku 的 {@code Android17Compat}（同一套思路），按本仓库风格重写。
 */
public final class Android17Compat {

    private static final String TAG = "ShizukuAndroid17";
    private static final int DEVICE_ID_DEFAULT = 0;

    private static volatile Object sPackageManager;
    private static volatile Method sGetPackageInfoMethod;
    private static volatile Method sGetApplicationInfoMethod;

    private static volatile Object sPermissionManager;
    private static volatile Method sGrantRuntimePermissionMethod;
    private static volatile Method sRevokeRuntimePermissionMethod;
    private static volatile Method sCheckPermissionMethod;
    private static volatile Method sCheckPermissionUidMethod;

    private Android17Compat() {
    }

    private static synchronized Object getPackageManager() throws Exception {
        if (sPackageManager == null) {
            IBinder binder = ServiceManager.getService("package");
            if (binder == null) {
                throw new IllegalStateException("package service is not available");
            }
            Class<?> stubClass = Class.forName("android.content.pm.IPackageManager$Stub");
            sPackageManager = stubClass.getDeclaredMethod("asInterface", IBinder.class)
                    .invoke(null, binder);
        }
        return sPackageManager;
    }

    private static synchronized Object getPermissionManager() throws Exception {
        if (sPermissionManager == null) {
            IBinder binder = ServiceManager.getService("permissionmgr");
            if (binder == null) {
                throw new IllegalStateException("permissionmgr service is not available");
            }
            Class<?> stubClass = Class.forName("android.permission.IPermissionManager$Stub");
            sPermissionManager = stubClass.getDeclaredMethod("asInterface", IBinder.class)
                    .invoke(null, binder);
        }
        return sPermissionManager;
    }

    public static PackageInfo getPackageInfo(String packageName, long flags, int userId) {
        try {
            return PackageManagerApis.getPackageInfoNoThrow(packageName, flags, userId);
        } catch (NoSuchMethodError e) {
            try {
                Object pm = getPackageManager();
                if (sGetPackageInfoMethod == null) {
                    synchronized (Android17Compat.class) {
                        if (sGetPackageInfoMethod == null) {
                            sGetPackageInfoMethod = findMethod(pm, "getPackageInfo",
                                    String.class, long.class);
                        }
                    }
                }
                if (sGetPackageInfoMethod != null) {
                    return (PackageInfo) invokeWithUserId(pm, sGetPackageInfoMethod,
                            packageName, flags, userId);
                }
            } catch (Throwable ex) {
                Log.e(TAG, "Android 17 fallback for getPackageInfo failed", ex);
            }
            return null;
        }
    }

    public static ApplicationInfo getApplicationInfo(String packageName, long flags, int userId) {
        try {
            return PackageManagerApis.getApplicationInfoNoThrow(packageName, flags, userId);
        } catch (NoSuchMethodError e) {
            try {
                Object pm = getPackageManager();
                if (sGetApplicationInfoMethod == null) {
                    synchronized (Android17Compat.class) {
                        if (sGetApplicationInfoMethod == null) {
                            sGetApplicationInfoMethod = findMethod(pm, "getApplicationInfo",
                                    String.class, long.class);
                        }
                    }
                }
                if (sGetApplicationInfoMethod != null) {
                    return (ApplicationInfo) invokeWithUserId(pm, sGetApplicationInfoMethod,
                            packageName, flags, userId);
                }
            } catch (Throwable ex) {
                Log.e(TAG, "Android 17 fallback for getApplicationInfo failed", ex);
            }
            return null;
        }
    }

    public static int checkPermission(String permissionName, String packageName, int userId) {
        try {
            return PermissionManagerApis.checkPermission(permissionName, packageName, userId);
        } catch (NoSuchMethodError e) {
            try {
                Object pm = getPermissionManager();
                if (sCheckPermissionMethod == null) {
                    synchronized (Android17Compat.class) {
                        if (sCheckPermissionMethod == null) {
                            sCheckPermissionMethod = findMethod(pm, "checkPermission",
                                    String.class, String.class);
                        }
                    }
                }
                if (sCheckPermissionMethod != null) {
                    return (int) invokeWithUserId(pm, sCheckPermissionMethod,
                            permissionName, packageName, userId);
                }
            } catch (Throwable ex) {
                Log.e(TAG, "Android 17 fallback for checkPermission(String, String, int) failed", ex);
            }
            return android.content.pm.PackageManager.PERMISSION_DENIED;
        } catch (RemoteException e) {
            return android.content.pm.PackageManager.PERMISSION_DENIED;
        }
    }

    public static int checkPermission(String permissionName, int uid) {
        try {
            return PermissionManagerApis.checkPermission(permissionName, uid);
        } catch (NoSuchMethodError e) {
            try {
                Object pm = getPermissionManager();
                if (sCheckPermissionUidMethod == null) {
                    synchronized (Android17Compat.class) {
                        if (sCheckPermissionUidMethod == null) {
                            sCheckPermissionUidMethod = findMethod(pm, "checkPermission",
                                    String.class, int.class);
                        }
                    }
                }
                if (sCheckPermissionUidMethod != null) {
                    Class<?>[] paramTypes = sCheckPermissionUidMethod.getParameterTypes();
                    // Android 17 在 permission 与 uid 之间插了 deviceId。
                    if (paramTypes.length == 3 && paramTypes[1] == int.class
                            && paramTypes[2] == int.class) {
                        return (int) sCheckPermissionUidMethod.invoke(
                                pm, permissionName, DEVICE_ID_DEFAULT, uid);
                    }
                    return (int) sCheckPermissionUidMethod.invoke(pm, permissionName, uid);
                }
            } catch (Throwable ex) {
                Log.e(TAG, "Android 17 fallback for checkPermission(String, int) failed", ex);
            }
            return android.content.pm.PackageManager.PERMISSION_DENIED;
        } catch (RemoteException e) {
            return android.content.pm.PackageManager.PERMISSION_DENIED;
        }
    }

    public static void grantRuntimePermission(String packageName, String permissionName, int userId)
            throws RemoteException {
        try {
            PermissionManagerApis.grantRuntimePermission(packageName, permissionName, userId);
        } catch (NoSuchMethodError e) {
            try {
                Object pm = getPermissionManager();
                if (sGrantRuntimePermissionMethod == null) {
                    synchronized (Android17Compat.class) {
                        if (sGrantRuntimePermissionMethod == null) {
                            sGrantRuntimePermissionMethod = findMethod(pm,
                                    "grantRuntimePermission", String.class, String.class);
                        }
                    }
                }
                if (sGrantRuntimePermissionMethod != null) {
                    invokeWithUserId(pm, sGrantRuntimePermissionMethod,
                            packageName, permissionName, userId);
                }
            } catch (Throwable ex) {
                Log.e(TAG, "Android 17 fallback for grantRuntimePermission failed", ex);
            }
        }
    }

    public static void revokeRuntimePermission(String packageName, String permissionName, int userId)
            throws RemoteException {
        try {
            PermissionManagerApis.revokeRuntimePermission(packageName, permissionName, userId);
        } catch (NoSuchMethodError e) {
            try {
                Object pm = getPermissionManager();
                if (sRevokeRuntimePermissionMethod == null) {
                    synchronized (Android17Compat.class) {
                        if (sRevokeRuntimePermissionMethod == null) {
                            sRevokeRuntimePermissionMethod = findMethod(pm,
                                    "revokeRuntimePermission", String.class, String.class);
                        }
                    }
                }
                if (sRevokeRuntimePermissionMethod != null) {
                    Class<?>[] paramTypes = sRevokeRuntimePermissionMethod.getParameterTypes();
                    // Android 17: (pkg, perm, deviceId, userId, reason)
                    if (paramTypes.length == 5 && paramTypes[4] == String.class) {
                        sRevokeRuntimePermissionMethod.invoke(pm, packageName, permissionName,
                                DEVICE_ID_DEFAULT, userId, "shizuku");
                    } else {
                        invokeWithUserId(pm, sRevokeRuntimePermissionMethod,
                                packageName, permissionName, userId);
                    }
                }
            } catch (Throwable ex) {
                Log.e(TAG, "Android 17 fallback for revokeRuntimePermission failed", ex);
            }
        }
    }

    /** 挑参数最多的那个同名重载（新系统只会往后加参数）。 */
    private static Method findMethod(Object obj, String name, Class<?>... prefixTypes) {
        Method best = null;
        for (Method method : obj.getClass().getMethods()) {
            if (!name.equals(method.getName())) {
                continue;
            }
            Class<?>[] paramTypes = method.getParameterTypes();
            if (paramTypes.length < prefixTypes.length) {
                continue;
            }
            boolean match = true;
            for (int i = 0; i < prefixTypes.length; i++) {
                if (paramTypes[i] != prefixTypes[i]) {
                    match = false;
                    break;
                }
            }
            if (match && (best == null
                    || paramTypes.length > best.getParameterTypes().length)) {
                best = method;
            }
        }
        return best;
    }

    /**
     * 把「老签名」的实参补齐到实际参数表。
     *
     * <p>调用方给的永远是 {@code (..., userId)} 这种老顺序；新签名在中间插了
     * {@code deviceId}，所以当实际参数比给的实参多一个时，把 deviceId 插在 userId 前。
     */
    private static Object invokeWithUserId(Object obj, Method method, Object... prefixArgs)
            throws Exception {
        Class<?>[] paramTypes = method.getParameterTypes();
        Object[] args = new Object[paramTypes.length];

        int prefixLen = prefixArgs.length - 1;
        int userIdIdx = prefixArgs.length - 1;
        Object userId = prefixArgs[userIdIdx];

        if (paramTypes.length == prefixArgs.length + 1) {
            System.arraycopy(prefixArgs, 0, args, 0, prefixLen);
            args[prefixLen] = DEVICE_ID_DEFAULT;
            args[prefixLen + 1] = userId;
            for (int i = prefixLen + 2; i < paramTypes.length; i++) {
                if (paramTypes[i] == int.class) {
                    args[i] = 0;
                } else if (paramTypes[i] == String.class) {
                    args[i] = null;
                }
            }
        } else {
            System.arraycopy(prefixArgs, 0, args, 0,
                    Math.min(prefixArgs.length, paramTypes.length));
            for (int i = prefixArgs.length; i < paramTypes.length; i++) {
                if (paramTypes[i] == int.class) {
                    args[i] = userId;
                }
            }
        }
        return method.invoke(obj, args);
    }
}
