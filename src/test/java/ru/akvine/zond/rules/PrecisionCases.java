package ru.akvine.zond.rules;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/** Один и тот же исходник исполняется на JVM и передаётся правилам анализа потока данных. */
final class PrecisionCases {
    interface Policy { int adjust(int n); }
    static class Subtract implements Policy { public int adjust(int n) { return n - 5; } }
    static class Add implements Policy { public int adjust(int n) { return n + 5; } }

    static int alias() {
        var items = new ArrayList<Integer>();
        var copy = items;
        copy.add(10);
        if (items.isEmpty()) return 0;
        return 12 / (items.get(0) - 10);
    }

    static int reassigned() {
        var items = new ArrayList<Integer>();
        items.add(12);
        var copy = items;
        copy = new ArrayList<>();
        copy.add(10);
        return 12 / (items.get(0) - 10);
    }

    private static boolean zero(int n) { return n == 0; }

    static int guarded(int n) {
        if (zero(n)) return 12 / n;
        return 0;
    }

    static int checked(int n) {
        if (zero(n)) return 0;
        return 12 / n;
    }

    static int linear(int n) {
        if (n >= 1 && n <= 100 && n + 1 == 5) return 12 / (n - 4);
        return 0;
    }

    static int changed(int n) {
        if (n < 1 || n > 100) return 0;
        int next = n + 1;
        n++;
        if (next == 5) return 12 / (n - 4);
        return 0;
    }

    static int concrete() {
        Policy p = new Subtract();
        return 12 / p.adjust(5);
    }

    static int other() {
        Policy p = new Add();
        return 12 / p.adjust(5);
    }

    static int index() { return List.of("a", "b").get(2).length(); }

    static int names() {
        int count = 0;
        for (String name : Set.of("a.A", "b.B")) {
            count += name.substring(0, name.lastIndexOf('.')).length();
        }
        return count;
    }

    static int absent() { return Optional.ofNullable((String) null).get().length(); }

    static int present() { return Optional.ofNullable("b").get().length(); }

    static int future() { return 12 / CompletableFuture.completedFuture(2).thenApply(n -> n - 2).join(); }

    static int completed() { return 12 / CompletableFuture.completedFuture(2).thenApply(n -> n + 2).join(); }
}
