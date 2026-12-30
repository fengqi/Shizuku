package moe.shizuku.common.util;

import android.content.pm.ApplicationInfo;
import android.content.pm.IPackageManager;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ParceledListSlice;
import android.content.pm.UserInfo;
import android.os.Build;
import android.os.IUserManager;
import android.os.RemoteException;
import android.permission.IPermissionManager;
import android.util.ArraySet;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import rikka.hidden.compat.PackageManagerApis;
import rikka.hidden.compat.PermissionManagerApis;
import rikka.hidden.compat.util.SystemServiceBinder;

/**
 * Compatibility wrappers for hidden platform APIs whose signatures or return types changed in
 * Android 16/17 (API 36/37), built on {@link SystemServiceBinder} so both the server and the
 * manager (via {@code ShizukuBinderWrapper}) share the same code path.
 */
public final class Android17Compat {

    private static final String TAG = "ShizukuAndroid17Compat";
    private static final int DEVICE_ID_DEFAULT = 0;
    private static final String PERSISTENT_DEVICE_ID_DEFAULT = "default:0";

    private static final SystemServiceBinder<IPackageManager> PACKAGE_MANAGER =
            new SystemServiceBinder<>("package", IPackageManager.Stub::asInterface);
    private static final SystemServiceBinder<IUserManager> USER_MANAGER =
            new SystemServiceBinder<>("user", IUserManager.Stub::asInterface);
    private static final SystemServiceBinder<IPermissionManager> PERMISSION_MANAGER =
            new SystemServiceBinder<>("permissionmgr", IPermissionManager.Stub::asInterface);

    private static final Map<String, List<Method>> METHOD_CACHE = new ConcurrentHashMap<>();
    private static volatile Method sInstalledPackagesMethod;

    private Android17Compat() {
    }

    /**
     * Android 17 changed {@code IPackageManager.getInstalledPackages(long, int)} to return
     * {@code PackageInfoList} (a subclass of {@link ParceledListSlice}), causing a
     * {@link NoSuchMethodError} when invoked with bytecode compiled against the old return type.
     * Resolving the method by parameter types on {@link IPackageManager} avoids encoding the
     * return type in the call site.
     */
    @SuppressWarnings("unchecked")
    @NonNull
    public static List<PackageInfo> getInstalledPackages(long flags, int userId) throws RemoteException {
        IPackageManager pm = PACKAGE_MANAGER.get();
        if (pm == null) {
            throw new IllegalStateException("Package manager service is unavailable");
        }
        try {
            Method method = getInstalledPackagesMethod();
            Object result = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    ? invokeUnwrapped(method, pm, flags, userId)
                    : invokeUnwrapped(method, pm, (int) flags, userId);
            if (result == null) {
                return Collections.emptyList();
            }
            if (result instanceof ParceledListSlice<?>) {
                List<PackageInfo> list = ((ParceledListSlice<PackageInfo>) result).getList();
                return list != null ? list : Collections.emptyList();
            }
            Method getList = result.getClass().getMethod("getList");
            Object list = invokeUnwrapped(getList, result);
            return list instanceof List<?> ? (List<PackageInfo>) list : Collections.emptyList();
        } catch (RemoteException | RuntimeException | Error e) {
            throw e;
        } catch (Throwable tr) {
            throw new IllegalStateException("getInstalledPackages failed", tr);
        }
    }

    @NonNull
    public static List<PackageInfo> getInstalledPackagesNoThrow(long flags, int userId) {
        try {
            return getInstalledPackages(flags, userId);
        } catch (Throwable tr) {
            Log.w(TAG, "getInstalledPackages failed for user " + userId, tr);
            return Collections.emptyList();
        }
    }

    /**
     * Android 16/17 replaced {@code IUserManager.getUsers(boolean, boolean, boolean)} with
     * {@code IUserManager.getUsers(boolean)}. Try both signatures so multi-user and profile
     * enumeration does not silently fall back to user 0.
     */
    @SuppressWarnings("unchecked")
    @NonNull
    public static List<UserInfo> getUsers(boolean excludeDying) throws RemoteException {
        IUserManager um = USER_MANAGER.get();
        if (um == null) {
            throw new IllegalStateException("User manager service is unavailable");
        }
        boolean preferSingleArg = Build.VERSION.SDK_INT < Build.VERSION_CODES.R
                || Build.VERSION.SDK_INT >= 36;
        Object[][] candidates = preferSingleArg
                ? new Object[][]{
                        new Object[]{excludeDying},
                        new Object[]{true, excludeDying, true}
                }
                : new Object[][]{
                        new Object[]{true, excludeDying, true},
                        new Object[]{excludeDying}
                };
        Invocation outcome = invokeOverloads(um, IUserManager.class, "getUsers", candidates);
        if (!outcome.ran) {
            throw new IllegalStateException("No matching IUserManager.getUsers signature found");
        }
        if (outcome.result instanceof List<?>) {
            return (List<UserInfo>) outcome.result;
        }
        return Collections.emptyList();
    }

    @NonNull
    public static Collection<Integer> getUserIdsNoThrow() {
        Set<Integer> result = new ArraySet<>();
        try {
            for (UserInfo ui : getUsers(true)) {
                if (ui != null) {
                    result.add(ui.id);
                }
            }
        } catch (Throwable tr) {
            Log.w(TAG, "getUsers failed, falling back to user 0", tr);
        }
        if (result.isEmpty()) {
            result.add(0);
        }
        return result;
    }

    @Nullable
    public static PackageInfo getPackageInfo(@Nullable String packageName, long flags, int userId) {
        try {
            return PackageManagerApis.getPackageInfo(packageName, flags, userId);
        } catch (NoSuchMethodError e) {
            IPackageManager pm = PACKAGE_MANAGER.get();
            if (pm == null) {
                return null;
            }
            try {
                Object flagArg = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                        ? flags
                        : (int) flags;
                Invocation outcome = invokeOverloads(pm, IPackageManager.class, "getPackageInfo",
                        new Object[]{packageName, flagArg, userId},
                        new Object[]{packageName, flagArg, DEVICE_ID_DEFAULT, userId});
                if (outcome.ran && outcome.result instanceof PackageInfo) {
                    return (PackageInfo) outcome.result;
                }
                Log.w(TAG, "No matching IPackageManager.getPackageInfo signature for " + packageName);
            } catch (Throwable tr) {
                Log.w(TAG, "getPackageInfo fallback failed for " + packageName, tr);
            }
            return null;
        } catch (Throwable tr) {
            Log.w(TAG, "getPackageInfo failed for " + packageName, tr);
            return null;
        }
    }

    @Nullable
    public static ApplicationInfo getApplicationInfo(@Nullable String packageName, long flags, int userId) {
        try {
            return PackageManagerApis.getApplicationInfo(packageName, flags, userId);
        } catch (NoSuchMethodError e) {
            IPackageManager pm = PACKAGE_MANAGER.get();
            if (pm == null) {
                return null;
            }
            try {
                Object flagArg = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                        ? flags
                        : (int) flags;
                Invocation outcome = invokeOverloads(pm, IPackageManager.class, "getApplicationInfo",
                        new Object[]{packageName, flagArg, userId},
                        new Object[]{packageName, flagArg, DEVICE_ID_DEFAULT, userId});
                if (outcome.ran && outcome.result instanceof ApplicationInfo) {
                    return (ApplicationInfo) outcome.result;
                }
                Log.w(TAG, "No matching IPackageManager.getApplicationInfo signature for " + packageName);
            } catch (Throwable tr) {
                Log.w(TAG, "getApplicationInfo fallback failed for " + packageName, tr);
            }
            return null;
        } catch (Throwable tr) {
            Log.w(TAG, "getApplicationInfo failed for " + packageName, tr);
            return null;
        }
    }

    public static int checkPermission(@Nullable String permName, @Nullable String pkgName, int userId) throws RemoteException {
        try {
            return PermissionManagerApis.checkPermission(permName, pkgName, userId);
        } catch (NoSuchMethodError e) {
            IPermissionManager perm = PERMISSION_MANAGER.get();
            if (perm != null) {
                // IPermissionManager orders packageName before permissionName on Android 12+.
                Invocation outcome = invokeOverloads(perm, IPermissionManager.class, "checkPermission",
                        new Object[]{pkgName, permName, PERSISTENT_DEVICE_ID_DEFAULT, userId},
                        new Object[]{pkgName, permName, DEVICE_ID_DEFAULT, userId},
                        new Object[]{pkgName, permName, userId});
                if (outcome.ran && outcome.result instanceof Integer) {
                    return (Integer) outcome.result;
                }
            }
            IPackageManager pm = PACKAGE_MANAGER.get();
            if (pm != null) {
                Invocation outcome = invokeOverloads(pm, IPackageManager.class, "checkPermission",
                        new Object[]{permName, pkgName, userId});
                if (outcome.ran && outcome.result instanceof Integer) {
                    return (Integer) outcome.result;
                }
            }
            Log.w(TAG, "No matching checkPermission(pkg) signature for " + permName);
            return PackageManager.PERMISSION_DENIED;
        }
    }

    public static int checkPermission(@Nullable String permName, int uid) throws RemoteException {
        try {
            return PermissionManagerApis.checkPermission(permName, uid);
        } catch (NoSuchMethodError e) {
            IPermissionManager perm = PERMISSION_MANAGER.get();
            if (perm != null) {
                Invocation outcome = invokeOverloads(perm, IPermissionManager.class, "checkUidPermission",
                        new Object[]{uid, permName, DEVICE_ID_DEFAULT},
                        new Object[]{permName, uid},
                        new Object[]{uid, permName});
                if (outcome.ran && outcome.result instanceof Integer) {
                    return (Integer) outcome.result;
                }
            }
            IPackageManager pm = PACKAGE_MANAGER.get();
            if (pm != null) {
                Invocation outcome = invokeOverloads(pm, IPackageManager.class, "checkUidPermission",
                        new Object[]{permName, uid},
                        new Object[]{uid, permName});
                if (outcome.ran && outcome.result instanceof Integer) {
                    return (Integer) outcome.result;
                }
            }
            Log.w(TAG, "No matching checkPermission(uid) signature for " + permName);
            return PackageManager.PERMISSION_DENIED;
        }
    }

    public static void grantRuntimePermission(@Nullable String packageName, @Nullable String permissionName, int userId) throws RemoteException {
        try {
            PermissionManagerApis.grantRuntimePermission(packageName, permissionName, userId);
        } catch (NoSuchMethodError e) {
            IPermissionManager perm = PERMISSION_MANAGER.get();
            if (perm == null) {
                throw new IllegalStateException("Permission manager service is unavailable");
            }
            Invocation outcome = invokeOverloads(perm, IPermissionManager.class, "grantRuntimePermission",
                    new Object[]{packageName, permissionName, PERSISTENT_DEVICE_ID_DEFAULT, userId},
                    new Object[]{packageName, permissionName, DEVICE_ID_DEFAULT, userId},
                    new Object[]{packageName, permissionName, userId});
            if (!outcome.ran) {
                throw new IllegalStateException("No matching grantRuntimePermission signature found");
            }
        }
    }

    public static boolean grantRuntimePermissionNoThrow(@Nullable String packageName, @Nullable String permissionName, int userId) {
        try {
            grantRuntimePermission(packageName, permissionName, userId);
            return true;
        } catch (Throwable tr) {
            Log.w(TAG, "grantRuntimePermission failed for " + packageName + " / " + permissionName, tr);
            return false;
        }
    }

    public static void revokeRuntimePermission(@Nullable String packageName, @Nullable String permissionName, int userId) throws RemoteException {
        try {
            PermissionManagerApis.revokeRuntimePermission(packageName, permissionName, userId);
        } catch (NoSuchMethodError e) {
            IPermissionManager perm = PERMISSION_MANAGER.get();
            if (perm == null) {
                throw new IllegalStateException("Permission manager service is unavailable");
            }
            Invocation outcome = invokeOverloads(perm, IPermissionManager.class, "revokeRuntimePermission",
                    new Object[]{packageName, permissionName, PERSISTENT_DEVICE_ID_DEFAULT, userId, null},
                    new Object[]{packageName, permissionName, DEVICE_ID_DEFAULT, userId, null},
                    new Object[]{packageName, permissionName, userId, null},
                    new Object[]{packageName, permissionName, DEVICE_ID_DEFAULT, userId},
                    new Object[]{packageName, permissionName, userId});
            if (!outcome.ran) {
                throw new IllegalStateException("No matching revokeRuntimePermission signature found");
            }
        }
    }

    public static boolean revokeRuntimePermissionNoThrow(@Nullable String packageName, @Nullable String permissionName, int userId) {
        try {
            revokeRuntimePermission(packageName, permissionName, userId);
            return true;
        } catch (Throwable tr) {
            Log.w(TAG, "revokeRuntimePermission failed for " + packageName + " / " + permissionName, tr);
            return false;
        }
    }

    private static Method getInstalledPackagesMethod() throws NoSuchMethodException {
        Method cached = sInstalledPackagesMethod;
        if (cached != null) {
            return cached;
        }
        Class<?> flagType = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                ? long.class
                : int.class;
        Method resolved = IPackageManager.class.getMethod("getInstalledPackages", flagType, int.class);
        sInstalledPackagesMethod = resolved;
        return resolved;
    }

    private static List<Method> overloads(Class<?> iface, String name) {
        String key = iface.getName() + "#" + name;
        List<Method> cached = METHOD_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        List<Method> found = new ArrayList<>();
        for (Method method : iface.getMethods()) {
            if (name.equals(method.getName())) {
                found.add(method);
            }
        }
        List<Method> result = Collections.unmodifiableList(found);
        METHOD_CACHE.putIfAbsent(key, result);
        return result;
    }

    private static final class Invocation {
        boolean ran;
        Object result;
    }

    private static Invocation invokeOverloads(
            Object target, Class<?> iface, String name, Object[]... candidates) throws RemoteException {
        List<Method> methods = overloads(iface, name);
        Invocation outcome = new Invocation();
        for (Object[] args : candidates) {
            for (Method method : methods) {
                if (!matchesParameterTypes(method.getParameterTypes(), args)) {
                    continue;
                }
                try {
                    outcome.result = invokeUnwrapped(method, target, args);
                    outcome.ran = true;
                    return outcome;
                } catch (IllegalArgumentException ignored) {
                } catch (RemoteException | RuntimeException | Error e) {
                    throw e;
                } catch (Throwable tr) {
                    throw new IllegalStateException(name + " invocation failed", tr);
                }
            }
        }
        return outcome;
    }

    private static boolean matchesParameterTypes(Class<?>[] paramTypes, Object[] args) {
        if (paramTypes.length != args.length) {
            return false;
        }
        for (int i = 0; i < paramTypes.length; i++) {
            Class<?> paramType = paramTypes[i];
            Object arg = args[i];
            if (arg == null) {
                if (paramType.isPrimitive()) {
                    return false;
                }
                continue;
            }
            if (paramType.isPrimitive()) {
                if ((paramType == int.class && !(arg instanceof Integer))
                        || (paramType == long.class && !(arg instanceof Long))
                        || (paramType == boolean.class && !(arg instanceof Boolean))) {
                    return false;
                }
            } else if (!paramType.isInstance(arg)) {
                return false;
            }
        }
        return true;
    }

    private static Object invokeUnwrapped(Method method, Object target, Object... args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            throw cause != null ? cause : e;
        }
    }
}
