package ru.relay.app;

import android.content.Context;
import android.content.Intent;
import android.net.ProxyInfo;
import android.net.VpnService;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.system.OsConstants;
import java.io.IOException;

/**
 * Hybrid proxy-first VpnService (Android 10+ / API 29+): advertises 127.0.0.1:<port> via
 * LinkProperties.HttpProxy with NO 0.0.0.0/0 full-device tunnel, plus scoped routes only for
 * Meta/Facebook IP prefixes so native messaging transports (WCCConnectionMEM, DGWClient, TigonMNS)
 * that ignore Android HTTP proxy still route through Relay.
 */
public class ProxyVpnService extends VpnService {
    private static final String ACTION_APPLY = "ru.relay.app.VPN_APPLY";
    private static int revision;
    private static final String EXTRA_PORT = "port";
    private static final Object LOCK = new Object();

    private static volatile ProxyVpnService instance;
    private static volatile ParcelFileDescriptor tun;
    private static volatile MetaTun bridge;
    private static volatile int activePort;
    private static volatile java.util.List<String> activeApps = java.util.Collections.emptyList();

    public static boolean supported() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q;
    }

    public static Intent prepareIntent(Context c) {
        if (!supported()) return null;
        try {
            return VpnService.prepare(c);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean prepared(Context c) {
        if (!supported()) return false;
        try {
            return VpnService.prepare(c) == null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isActive(int port) {
        MetaTun current = bridge;
        return port > 0 && tun != null && current != null && !current.isClosed() && activePort == port;
    }

    static boolean matches(int port, org.json.JSONArray apps) {
        synchronized (LOCK) {
            if (!isActive(port) || activeApps.size() != (apps == null ? 0 : apps.length())) return false;
            java.util.ArrayList<String> expected = new java.util.ArrayList<>();
            for (int i = 0; i < activeApps.size(); i++) expected.add(apps.optString(i));
            java.util.Collections.sort(expected);
            return activeApps.equals(expected);
        }
    }

    public static boolean start(Context c, int port, java.util.ArrayList<String> apps) {
        if (!prepared(c) || port <= 0) return false;
        java.util.Collections.sort(apps);
        synchronized (LOCK) {
            // Cancel older queued starts, including an A -> B -> A change.
            int request = ++revision;
            if (isActive(port) && activeApps.equals(apps)) return true;
            Intent intent = new Intent(c, ProxyVpnService.class)
                .setAction(ACTION_APPLY).putExtra("revision", request)
                .putStringArrayListExtra("apps", apps).putExtra(EXTRA_PORT, port);
            try {
                return c.startService(intent) != null;
            } catch (IllegalStateException | SecurityException bgRestricted) {
                return false;
            }
        }
    }

    public static void stop(Context c) {
        synchronized (LOCK) {
            revision++;
            closeTunLocked();
            ProxyVpnService svc = instance;
            if (svc != null) {
                svc.stopSelf();
            }
        }
        try {
            c.stopService(new Intent(c, ProxyVpnService.class));
        } catch (Throwable ignored) {}
    }

    public static void refreshUnderlying() {
        ProxyVpnService svc = instance;
        if (svc != null && tun != null) {
            try {
                svc.setUnderlyingNetworks(null);
            } catch (Throwable ignored) {}
        }
    }

    private static void closeTunLocked() {
        activePort = 0;
        activeApps = java.util.Collections.emptyList();
        MetaTun currentBridge = bridge;
        bridge = null;
        if (currentBridge != null) {
            currentBridge.close();
        }
        ParcelFileDescriptor current = tun;
        tun = null;
        if (current != null) {
            try { current.close(); } catch (IOException ignored) {}
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        int port = intent == null ? 0 : intent.getIntExtra(EXTRA_PORT, 0);
        synchronized (LOCK) {
            if (!ACTION_APPLY.equals(action) || port <= 0 || !supported() ||
                    intent.getIntExtra("revision", -1) != revision) {
                if (tun == null) stopSelf(startId);
                return START_NOT_STICKY;
            }
            java.util.ArrayList<String> apps = intent.getStringArrayListExtra("apps");
            if (apps == null) apps = new java.util.ArrayList<>();
            if (tun != null && bridge != null && !bridge.isClosed() && activePort == port && apps.equals(activeApps)) {
                return START_STICKY;
            }
            ParcelFileDescriptor next = establishProxyOnly(port, apps);
            if (next == null) {
                closeTunLocked();
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            MetaTun nextBridge;
            try {
                nextBridge = new MetaTun(next.getFileDescriptor(), port);
            } catch (Throwable failed) {
                try { next.close(); } catch (IOException ignored) {}
                closeTunLocked();
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            MetaTun oldBridge = bridge;
            ParcelFileDescriptor old = tun;
            activeApps = apps;
            tun = next;
            bridge = nextBridge;
            activePort = port;
            if (oldBridge != null) oldBridge.close();
            if (old != null) {
                try { old.close(); } catch (IOException ignored) {}
            }
        }
        return START_STICKY;
    }

    private ParcelFileDescriptor establishProxyOnly(int port, java.util.List<String> apps) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null;
        try {
            Builder b = new Builder();
            b.setSession("Relay");
            b.setMtu(1500);
            b.addAddress("10.255.255.2", 32);
            boolean hasIpv6 = false;
            try {
                b.addAddress("fd00:7265:6c61:79::2", 128);
                hasIpv6 = true;
            } catch (Throwable ignored) {}
            // No 0.0.0.0/0 or ::/0 full-device tunnel: general apps use LinkProperties.HttpProxy,
            // while scoped Meta/Facebook prefixes route into MetaTun for non-proxy-aware messaging.
            b.addRoute("10.255.255.2", 32);
            for (MetaRoutes.Prefix p : MetaRoutes.IPV4) {
                b.addRoute(p.address, p.prefixLength);
            }
            if (hasIpv6) {
                for (MetaRoutes.Prefix p : MetaRoutes.IPV6) {
                    try { b.addRoute(p.address, p.prefixLength); }
                    catch (Throwable ignored) { /* Skip IPv6 prefix if kernel rejects it. */ }
                }
            }
            b.setHttpProxy(ProxyInfo.buildDirectProxy("127.0.0.1", port));
            b.allowBypass();
            b.allowFamily(OsConstants.AF_INET);
            b.allowFamily(OsConstants.AF_INET6);
            b.setMetered(false);
            java.util.Set<String> direct = new java.util.HashSet<>(apps);
            direct.add(getPackageName());
            for (String name : direct) {
                try { b.addDisallowedApplication(name); }
                catch (android.content.pm.PackageManager.NameNotFoundException removed) { /* uninstalled */ }
            }
            return b.establish();
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Override
    public void onRevoke() {
        synchronized (LOCK) {
            if (instance == this) {
                revision++;
                closeTunLocked();
            }
        }
        stopSelf();
        super.onRevoke();
    }

    @Override
    public void onDestroy() {
        synchronized (LOCK) {
            if (instance == this) {
                closeTunLocked();
                instance = null;
            }
        }
        super.onDestroy();
    }
}
