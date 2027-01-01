package ru.relay.app;

import java.util.*;

public class ExclusionsCheck {
    public static void main(String[] args) {
        var first = new Exclusions(List.of("manual"), Set.of(), Set.of(),
                Set.of("manual", "game"), Set.of("game"),false);
        if (!first.active.equals(List.of("manual", "game"))) throw new AssertionError("discovery");
        var removed = new Exclusions(List.of("manual"), first.dormant, first.seen,
                Set.of("game"), Set.of("game"),false);
        if (!removed.active.isEmpty() || !removed.dormant.equals(Set.of("manual")))
            throw new AssertionError("opt-out or removal");
        var restored = new Exclusions(removed.active, removed.dormant, removed.seen,
                Set.of("manual", "game", "new"), Set.of("game", "new"),false);
        if (!restored.active.equals(List.of("manual", "new"))) throw new AssertionError("reinstall");
        var merged = Exclusions.merge(List.of("camera","old"), List.of("manual","old"), restored.active);
        if (!merged.equals(List.of("camera","new"))) throw new AssertionError("concurrent edit");
        var games = Set.of("com.SmokedStudios.CSim2","com.greylab.alias","com.nekki.shadowfight");
        var installed = new HashSet<>(Exclusions.DEFAULTS);
        installed.remove("com.ss.android.ugc.trill");
        var automatic = new HashSet<>(installed);
        installed.addAll(games);
        installed.add("manual");
        var legacy = new ArrayList<>(games);
        legacy.add("manual");
        var seen = new HashSet<>(games);
        seen.add("removed.game");
        seen.add("ru.sberbankmobile");
        var migrated = new Exclusions(legacy,Set.of("removed.game"),seen,installed,automatic,true);
        if (!migrated.dormant.isEmpty() || migrated.active.size() != 15 ||
                !migrated.active.containsAll(automatic) || !migrated.active.get(0).equals("manual"))
            throw new AssertionError("migration " + migrated.active);
        migrated.active.remove("ru.sberbankmobile");
        migrated.active.add("com.greylab.alias");
        var again = new Exclusions(migrated.active,Set.of(),migrated.seen,installed,automatic,false);
        if (!again.active.equals(migrated.active)) throw new AssertionError("post-migration edit");
        var services = new Exclusions(List.of("com.google.android.gms","com.oplus.accesscard"),
                Set.of(),Set.of("com.google.android.gms","com.oplus.accesscard"),
                Set.of("com.google.android.gms","com.oplus.accesscard"),Set.of(),false);
        if (!services.active.isEmpty() || !services.seen.isEmpty()) throw new AssertionError("NFC services");
        var manual = new Exclusions(List.of("com.google.android.gms"),Set.of(),services.seen,
                Set.of("com.google.android.gms"),Set.of(),false);
        if (manual.active.size()!=1) throw new AssertionError("explicit service selection");
        System.out.println("Android exclusion checks passed");
    }
}
