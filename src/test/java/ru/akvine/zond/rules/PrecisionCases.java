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

    private static int sum(int x, int y) {
        int copy = x;
        x++;
        copy += y;
        return copy;
    }

    private static boolean ten(int x, int y) { return x + y == 10; }

    static int viaSum(int x, int y) {
        if (x + y == 10) return 12 / (sum(x, y) - 10);
        return 0;
    }

    static int shifted(int x, int y) {
        if (x + y == 10) return 12 / (sum(x, y) - 9);
        return 0;
    }

    static int viaPredicate(int x, int y) {
        if (ten(x, y)) return 12 / (x + y - 10);
        return 0;
    }

    static int updated(int x, int y) {
        if (!ten(x, y)) return 0;
        x++;
        return 12 / (x + y - 10);
    }

    static int stored(int x) {
        int[] values = {x, x};
        return 12 / (values[0] - x);
    }

    static int overwritten(int x) {
        int[] values = {x, x};
        int[] alias = values;
        alias[0] = x + 1;
        return 12 / (values[0] - x);
    }

    static final class Box {
        int n;
        Box next;
        Box(int n) { this.n = n; }
        int value() { return n; }
    }

    static int receiver() {
        Box a = new Box(0);
        Box b = new Box(1);
        return 12 / a.value() + 12 / b.value();
    }

    static int distinct() {
        Box a = new Box(0);
        Box b = new Box(1);
        a.n = 2;
        return 12 / b.value();
    }

    static int linked() {
        Box a = new Box(1);
        Box b = new Box(2);
        a.next = b;
        b.n = 0;
        return 12 / a.next.n;
    }

    static int detached() {
        Box a = new Box(1);
        Box b = new Box(2);
        a.next = b;
        a.next = new Box(0);
        a.next.n = 0;
        return 12 / b.n;
    }

    private static void validate(int n) {
        if (n == 0) throw new IllegalArgumentException();
    }

    static int exceptional(int n) {
        try { validate(n); }
        catch (IllegalArgumentException ex) { return 12 / n; }
        return 0;
    }

    static int normal(int n) {
        try { validate(n); }
        catch (IllegalArgumentException ex) { return 0; }
        return 12 / n;
    }

    static int stride() {
        int i = 0;
        while (i < 10) i += 3;
        return 12 / (i - 12);
    }

    static int earlyBreak() {
        int i = 0;
        for (; i < 10; i += 3) if (i == 6) break;
        return 12 / (i - 12);
    }

    static int rounded() {
        float n = 16777216f;
        return 12 / (int) ((n + 1f) - n);
    }

    static int precise() {
        double n = 16777216d;
        return 12 / (int) ((n + 1d) - n);
    }

    private static int shift(int x) {
        if (x < 0) return x - 1;
        if (x == 0) return 7;
        return x + 1;
    }

    static int negative(int x) {
        if (x < 0) return 12 / (shift(x) - x + 1);
        return 0;
    }

    static int positive(int x) {
        if (x > 0) return 12 / (shift(x) - x + 1);
        return 0;
    }

    static int sameBox(Box a, Box b) {
        if (a == b) {
            a.n = 0;
            return 12 / b.n;
        }
        return 0;
    }

    static int otherBox(Box a, Box b) {
        if (a != b) {
            b.n = 3;
            a.n = 0;
            return 12 / b.n;
        }
        return 0;
    }

    static int alternatives(int i) {
        int x, y;
        if (i < 0) { x = 2; y = 9; }
        else if (i > 0) { x = 3; y = 5; }
        else { x = 7; y = 0; }
        if (x > 4) return 12 / y;
        return 0;
    }

    static int reassignedAlternative(int i) {
        int x, y;
        if (i < 0) { x = 2; y = 9; }
        else if (i > 0) { x = 3; y = 5; }
        else { x = 7; y = 0; }
        y++;
        if (x > 4) return 12 / y;
        return 0;
    }

    static int twice(int n) { return n <= 0 ? 0 : once(n - 1); }
    static int once(int n) { return n <= 0 ? 0 : twice(n - 1); }
    static int recursion(int n) { return 12 / twice(n); }
    static int guardedRecursion(int n) { return 12 / (twice(n) + 1); }

    static int readAfterWrite(int[] a, int i, int j, int n) {
        int[] alias = a;
        alias[i] = n;
        if (i == j) return 12 / (a[j] - n);
        return 0;
    }

    static int readAfterUpdate(int[] a, int i, int j, int n) {
        a[i] = n;
        a[j] = n + 1;
        if (i == j) return 12 / (a[i] - n);
        return 0;
    }

    static int indexFromCell(int[] a, int i, int j) {
        a[i] = a.length;
        if (i == j) return a[a[j]];
        return 0;
    }

    static int validCell(int[] a, int i, int j) {
        a[i] = a.length - 1;
        if (i == j) return a[a[j]];
        return 0;
    }

    static int matchingText(String s) {
        if (s.equals("hello")) return s.charAt(5);
        return 0;
    }

    static int longerText(String s) {
        if (s.startsWith("hello")) return s.charAt(5);
        return 0;
    }

    static int paired(int n) {
        int r = 0;
        if (n < 0) return 0;
        for (int i = 0, j = 2; i < n; i++, j++) r += 12 / (j - i - 2);
        return r;
    }

    static int otherOffset(int n) {
        int r = 0;
        if (n < 0) return 0;
        for (int i = 0, j = 3; i < n; i++, j++) r += 12 / (j - i - 2);
        return r;
    }

    static int async() {
        return 12 / CompletableFuture.supplyAsync(() -> 7).thenApplyAsync(x -> x - 7).join();
    }

    static int asyncUpdated() {
        return 12 / CompletableFuture.supplyAsync(() -> 7).thenApplyAsync(x -> x + 7).join();
    }

    static int floor() { return 12 / Math.floorDiv(3, 5); }
    static int floorNegative() { return 12 / Math.floorDiv(-3, 5); }
}
