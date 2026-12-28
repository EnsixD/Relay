package ru.relay.app;

import java.util.*;

public class ExclusionsCheck {
    public static void main(String[] args) {
        var first = new Exclusions(List.of("manual"), Set.of(), Set.of(),
                Set.of("manual", "game"), Set.of("game"));
        if (!first.active.equals(List.of("manual", "game"))) throw new AssertionError("discovery");
        var removed = new Exclusions(List.of("manual"), first.dormant, first.seen,
                Set.of("game"), Set.of("game"));
        if (!removed.active.isEmpty() || !removed.dormant.equals(Set.of("manual")))
            throw new AssertionError("opt-out or removal");
        var restored = new Exclusions(removed.active, removed.dormant, removed.seen,
                Set.of("manual", "game", "new"), Set.of("game", "new"));
        if (!restored.active.equals(List.of("manual", "new"))) throw new AssertionError("reinstall");
        var merged = Exclusions.merge(List.of("camera","old"), List.of("manual","old"), restored.active);
        if (!merged.equals(List.of("camera","new"))) throw new AssertionError("concurrent edit");
        System.out.println("Android exclusion checks passed");
    }
}
