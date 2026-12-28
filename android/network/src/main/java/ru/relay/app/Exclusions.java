package ru.relay.app;

import java.util.*;

/** Reconcile installed packages without undoing an explicit opt-out. */
final class Exclusions {
    final List<String> active;
    final Set<String> dormant;
    final Set<String> seen;

    Exclusions(Collection<String> chosen, Set<String> missing, Set<String> known,
               Set<String> installed, Set<String> automatic) {
        Set<String> selected = new LinkedHashSet<>(chosen);
        selected.addAll(new TreeSet<>(missing));
        seen = new HashSet<>(known);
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
