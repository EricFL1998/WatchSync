package io.github.watchsync;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

/** Keeps native account identifiers out of packets and binds consent to the original account pair. */
final class HealthSession {
    private static final long LEASE = 65_000L;
    private static final AtomicInteger SAMSUNG_CHANGE = new AtomicInteger();
    private static final AtomicInteger XIAOMI_CHANGE = new AtomicInteger();
    private final SharedPreferences state;
    private final String key;
    private String approved;
    private boolean approvalRequested;
    private String source, target;
    private long sourceUntil, targetUntil;

    HealthSession(SharedPreferences state, String key) {
        this.state = state;
        this.key = key;
        approved = state.getString(key, null);
        approvalRequested = state.getBoolean(key + "_requested", false);
    }

    boolean record(boolean reading, String identity, long now) {
        if (identity != null && !identity.matches("[0-9a-f]{64}")) identity = null;
        if (reading) {
            boolean changed = !Objects.equals(source, identity) || identity != null && now >= sourceUntil;
            source = identity;
            sourceUntil = now + LEASE;
            return changed;
        }
        boolean changed = !Objects.equals(target, identity) || identity != null && now >= targetUntil;
        target = identity;
        targetUntil = now + LEASE;
        return changed;
    }

    boolean approves(long now) {
        if (source == null || target == null || now >= sourceUntil || now >= targetUntil) return false;
        String pair = fingerprint("watchsync-pair", source, target);
        if (approved == null) {
            if (!approvalRequested || !state.edit().putString(key, pair).remove(key + "_requested").commit()) return false;
            approved = pair;
            approvalRequested = false;
        }
        return approved.equals(pair);
    }

    String waiting(long now) {
        return source == null || target == null || now >= sourceUntil || now >= targetUntil
            ? "account_unavailable" : "account_changed";
    }

    boolean matches(boolean reading, String identity, long now) {
        return identity != null && identity.equals(reading ? source : target) && approves(now);
    }

    String approvedPair() { return approved; }

    void editApproval(SharedPreferences.Editor editor, boolean authorize) {
        editor.remove(key).putBoolean(key + "_requested", authorize);
    }

    void configureApproval(boolean authorize) {
        approved = null;
        approvalRequested = authorize;
    }

    static Bundle identify(String identity) {
        var data = new Bundle();
        data.putString("session", identity);
        return data;
    }

    // Samsung Health 7.1.4.003 sets and clears this native hash through SHealthAccountManager.
    @SuppressWarnings("deprecation")
    static String samsung(Context context) {
        if (SAMSUNG_CHANGE.get() != 0) return null;
        var account = context.getSharedPreferences("framework_state_sharedpreferences", Context.MODE_MULTI_PROCESS);
        return fingerprint("samsung", account.getString("pref_health_account_hashed_id", null));
    }

    static void watchSamsungAccount(WatchModule module, Context app, ClassLoader loader) {
        WatchModule.safely("Samsung Health account lifecycle", () -> {
            String account = "com.samsung.android.service.health.server.account.";
            Class<?> manager = Reflect.type(loader, account + "SHealthAccountManager");
            Class<?> type = Reflect.type(loader, account + "AccountType");
            for (Method method : new Method[]{Reflect.method(manager, "processAccountSignOut", Context.class),
                    Reflect.method(manager, "setsCurrentAccount", Context.class, String.class, type),
                    Reflect.method(manager, "updateAccountSignIn", Context.class, String.class)}) {
                watchIdentityChange(module, app, method, SAMSUNG_CHANGE, "health_source_session", "scale_target_session");
            }
        });
    }

    static void watchXiaomiAccount(WatchModule module, Context app, ClassLoader loader) {
        WatchModule.safely("Xiaomi Health account lifecycle", () -> {
            Class<?> manager = Reflect.type(loader, "com.xiaomi.fitness.account.manager.AccountManagerImpl");
            Class<?> region = Reflect.type(loader, "com.xiaomi.fitness.login.region.RegionManagerImpl");
            for (Method method : new Method[]{Reflect.method(manager, "onLoginSuccess$account_release"),
                    Reflect.method(manager, "onLogoutSuccess$account_release"),
                    Reflect.method(region, "setCurrentRegion", String.class)}) {
                watchIdentityChange(module, app, method, XIAOMI_CHANGE, "scale_source_session", "health_target_session");
            }
        });
    }

    private static void watchIdentityChange(WatchModule module, Context app, Method method, AtomicInteger transition,
            String first, String second) {
        module.hook(method).intercept(chain -> {
            transition.incrementAndGet();
            try {
                invalidate(app, first);
                invalidate(app, second);
                return chain.proceed();
            } finally {
                transition.decrementAndGet();
            }
        });
    }

    static void invalidate(Context app, String endpoint) {
        try { SyncProvider.call(app, endpoint, null, null); }
        catch (RuntimeException unavailable) { }
    }

    static final class Xiaomi {
        private static final String ACCOUNT = "com.xiaomi.fitness.account.";
        private static final String REGION = "com.xiaomi.fitness.login.export.";
        private final Method getAccount, getRegion;
        private final Class<?> accountManager, regionManager;

        Xiaomi(ClassLoader loader) throws Exception {
            accountManager = Reflect.type(loader, ACCOUNT + "manager.AccountManager");
            regionManager = Reflect.type(loader, REGION + "RegionManager");
            getAccount = Reflect.method(Reflect.type(loader, ACCOUNT + "extensions.AccountManagerExtKt"),
                "getInstance", Reflect.type(loader, ACCOUNT + "manager.AccountManager$Companion"));
            getRegion = Reflect.method(Reflect.type(loader, REGION + "RegionExtKt"),
                "getInstance", Reflect.type(loader, REGION + "RegionManager$Companion"));
        }

        String current() throws Exception {
            if (XIAOMI_CHANGE.get() != 0) return null;
            Class<?>[] noArgs = {};
            Object account = getAccount.invoke(null, Reflect.field(accountManager, "Companion").get(null));
            if (account == null || !Boolean.TRUE.equals(Reflect.invoke(account, "isLogin", noArgs))) return null;
            Object region = getRegion.invoke(null, Reflect.field(regionManager, "Companion").get(null));
            if (region == null) return null;
            return fingerprint("xiaomi", (String) Reflect.invoke(account, "getUserId", noArgs),
                (String) Reflect.invoke(region, "getCurrentRegion", noArgs));
        }
    }

    static String fingerprint(String namespace, String... values) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(namespace.getBytes(StandardCharsets.UTF_8));
            for (String value : values) {
                if (value == null || value.isBlank() || value.length() > 256 || value.indexOf('\0') >= 0) return null;
                digest.update((byte) 0);
                digest.update(value.getBytes(StandardCharsets.UTF_8));
            }
            var result = new StringBuilder(64);
            for (byte value : digest.digest()) {
                result.append(Character.forDigit((value >>> 4) & 15, 16));
                result.append(Character.forDigit(value & 15, 16));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException missing) {
            throw new AssertionError(missing);
        }
    }
}
