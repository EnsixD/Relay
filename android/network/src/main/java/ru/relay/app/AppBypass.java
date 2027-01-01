package ru.relay.app;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import java.util.*;

/** Offline discovery in this Android user profile. Never send the inventory to a server. */
final class AppBypass {
    // HCE payment metadata is also advertised by system services and access cards.
    private static final Set<String> WALLETS = new HashSet<>(Arrays.asList(
        "ru.nspk.mirpay", "com.google.android.apps.walletnfcrel", "com.samsung.android.spay",
        "com.huawei.wallet", "ru.yandex.pay", "com.cardsmobile.mw3"));

    @SuppressWarnings("deprecation")
    static Set<String> automatic(Context context, Set<String> installed) {
        PackageManager pm = context.getPackageManager();
        Set<String> result = new TreeSet<>();
        for (ApplicationInfo app : pm.getInstalledApplications(0)) {
            if (app.packageName.equals(context.getPackageName())) continue;
            installed.add(app.packageName);
            if (MetaRoutes.isMetaPackage(app.packageName)) continue;
            if (WALLETS.contains(app.packageName) || Exclusions.DEFAULTS.contains(app.packageName))
                result.add(app.packageName);
        }
        return result;
    }
}
