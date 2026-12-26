package ru.relay.app;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.XmlResourceParser;
import android.nfc.cardemulation.CardEmulation;
import android.nfc.cardemulation.HostApduService;
import android.nfc.cardemulation.OffHostApduService;
import java.util.*;
import org.xmlpull.v1.XmlPullParser;

/** Offline discovery in this Android user profile. Never send the inventory to a server. */
final class AppBypass {
    private static final Set<String> WALLETS = new HashSet<>(Arrays.asList(
        "ru.nspk.mirpay", "com.google.android.apps.walletnfcrel", "com.samsung.android.spay",
        "com.huawei.wallet", "ru.yandex.pay", "com.cardsmobile.mw3"));

    private static void paymentApps(PackageManager pm, String action, String meta, Set<String> result) {
        for (ResolveInfo resolved : pm.queryIntentServices(new Intent(action),
                PackageManager.GET_META_DATA | PackageManager.MATCH_DISABLED_COMPONENTS)) {
            try (XmlResourceParser xml = resolved.serviceInfo.loadXmlMetaData(pm, meta)) {
                if (xml == null) continue;
                while (xml.next() != XmlPullParser.END_DOCUMENT) {
                    if (xml.getEventType() != XmlPullParser.START_TAG || !"aid-group".equals(xml.getName())) continue;
                    String category = xml.getAttributeValue("http://schemas.android.com/apk/res/android", "category");
                    if (CardEmulation.CATEGORY_PAYMENT.equals(category)) {
                        result.add(resolved.serviceInfo.packageName);
                        break;
                    }
                }
            } catch (Exception ignored) { /* A package may disappear during enumeration. */ }
        }
    }

    static Set<String> automatic(Context context) {
        PackageManager pm = context.getPackageManager();
        Set<String> result = new TreeSet<>();
        for (ApplicationInfo app : pm.getInstalledApplications(0)) {
            if (WALLETS.contains(app.packageName) || app.category == ApplicationInfo.CATEGORY_GAME)
                result.add(app.packageName);
        }
        paymentApps(pm, HostApduService.SERVICE_INTERFACE, HostApduService.SERVICE_META_DATA, result);
        paymentApps(pm, OffHostApduService.SERVICE_INTERFACE, OffHostApduService.SERVICE_META_DATA, result);
        return result;
    }
}
