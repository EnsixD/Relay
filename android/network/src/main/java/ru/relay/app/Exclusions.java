package ru.relay.app;

import java.util.*;

/** Reconcile installed packages without undoing an explicit opt-out. */
final class Exclusions {
    // Exact IDs only. Never infer payment support from an app category or its label.
    static final Set<String> DEFAULTS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "ru.dns.shop.android", "ru.vtb24.mobilebanking.android", "ru.sberbankmobile",
        "com.wildberries.ru", "ru.ozon.app.android", "com.github.android",
        "com.valvesoftware.android.steam.community", "ru.tele2.mytele2", "ru.mts.mymts",
        "ru.beeline.services", "com.zhiliaoapp.musically", "com.ss.android.ugc.trill",
        "com.vkontakte.android", "com.avito.android", "ru.rostel")));

    final List<String> active;
    final Set<String> dormant;
    final Set<String> seen;

    Exclusions(Collection<String> chosen, Set<String> missing, Set<String> known,
               Set<String> installed, Set<String> automatic, boolean migrate) {
        Set<String> selected = new LinkedHashSet<>(chosen);
        selected.addAll(new TreeSet<>(missing));
        seen = new HashSet<>(known);
        // Old NFC discovery also picked up Android service packages. Once
        // removed from seen, these can still be selected explicitly by the user.
        for (String id : Arrays.asList("com.google.android.gms", "com.oplus.accesscard")) {
            if (seen.remove(id)) selected.remove(id);
        }
        if (migrate) {
            // Previous builds tracked auto-added games together with payment apps.
            // Retire only old automatic choices, including dormant games. Reapply
            // the requested defaults once. Subsequent opt-outs remain authoritative.
            selected.removeIf(id -> known.contains(id) && !automatic.contains(id) && !DEFAULTS.contains(id));
            seen.removeAll(DEFAULTS);
        }
        for (String id : new TreeSet<>(automatic)) {
            if (seen.add(id)) selected.add(id);
        }
        dormant = new HashSet<>(selected);
        dormant.removeAll(installed);
        selected.retainAll(installed);
        active = new ArrayList<>(selected);
    }

    // Keep discoveries made while a settings form was open. A removed package
    // must not be copied back from an old form into the live profile.
    static List<String> merge(List<String> edited, List<String> original, List<String> current) {
        Set<String> result = new LinkedHashSet<>(edited);
        Set<String> old = new HashSet<>(original);
        Set<String> now = new HashSet<>(current);
        result.removeIf(id -> old.contains(id) && !now.contains(id));
        for (String id : current) if (!old.contains(id)) result.add(id);
        return new ArrayList<>(result);
    }
}
