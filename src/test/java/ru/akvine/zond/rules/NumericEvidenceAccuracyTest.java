package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.AbsOfHashCodeRule;
import ru.akvine.zond.rules.logical.CompareToEqualsOneRule;
import ru.akvine.zond.rules.logical.FloatingPointEqualityRule;
import ru.akvine.zond.rules.logical.IdenticalOperandsRule;
import ru.akvine.zond.rules.logical.InvalidShiftDistanceRule;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class NumericEvidenceAccuracyTest {
    @Test
    public void recognizesFullWidthHashConversionsAndUuidHalves() {
        String code = """
                import java.util.UUID;
                import com.google.common.hash.HashCode;
                class Bucket {
                    void assign(UUID key, HashCode digest) {
                        int bucket = Math.abs(digest.asInt());
                        long first = Math.abs(digest.asLong());
                        long second = Math.abs(digest.padToLong());
                        long low = Math.abs(key.getLeastSignificantBits());
                        long high = Math.abs(key.getMostSignificantBits());
                        int safe = Math.abs(digest.asInt()) % 16;
                        long remainder = Math.abs(key.getLeastSignificantBits() % 101);
                        long index = Math.floorMod(digest.asLong(), 17);
                        UUID generated = UUID.randomUUID();
                        long versioned = Math.abs(generated.getMostSignificantBits());
                        HashCode shortDigest = HashCode.fromInt(bucket);
                        long padded = Math.abs(shortDigest.padToLong());
                    }
                }
                """;
        assertThat(RuleTests.lines(new AbsOfHashCodeRule(), code)).containsExactly(5, 6, 7, 8, 9);
    }

    @Test
    public void resolvesHashTypesThroughChainedCallsWithoutGuessingByMethodName(@TempDir Path root)
            throws IOException {
        Path api = Files.createDirectories(root.resolve("com/google/common/hash"));
        Files.writeString(api.resolve("HashCode.java"), """
                package com.google.common.hash;
                public abstract class HashCode {
                    public abstract int asInt();
                    public abstract long asLong();
                    public abstract long padToLong();
                    public static native HashCode fromInt(int value);
                }
                """);
        Files.writeString(root.resolve("Bucket.java"), """
                import com.google.common.hash.HashCode;
                abstract class Bucket {
                    abstract HashCode digest(String key);
                    void assign(String key) {
                        int bucket = Math.abs(digest(key).asInt());
                        long first = Math.abs(digest(key).asLong());
                        long second = Math.abs(digest(key).padToLong());
                        long narrow = Math.abs(HashCode.fromInt(1).padToLong());
                        long versioned = Math.abs(java.util.UUID.randomUUID().getMostSignificantBits());
                    }
                }
                """);
        List<SourceFile> files = new FileSystemSourceLoader().load(root).sources();
        AbsOfHashCodeRule rule = new AbsOfHashCodeRule();
        assertThat(files.stream().flatMap(file -> rule.check(file).stream()))
                .extracting(Violation::line).containsExactly(5, 6, 7);
    }

    @Test
    public void excludesShadowedTypesAndBoundedCustomMethods() {
        String code = """
                class UUID { long getLeastSignificantBits() { return 7; } }
                class HashCode { int asInt() { return 3; } }
                class Random { int nextInt() { return 5; } }
                class Bucket {
                    int assign(Random r, UUID key, HashCode digest) {
                        long low = Math.abs(key.getLeastSignificantBits());
                        int part = Math.abs(digest.asInt());
                        return r.nextInt() % 101;
                    }
                }
                """;
        assertThat(RuleTests.lines(new AbsOfHashCodeRule(), code)).isEmpty();
    }

    @Test
    public void separatesBiasedRemaindersFromInvalidIndicesAndExplicitNormalization() {
        String code = """
                import java.util.Random;
                class Bucket {
                    long sample(Random random, int[] data) {
                        System.out.println(random.nextInt() % 100);
                        int item = data[random.nextInt() % 11];
                        System.out.println(random.nextInt(100));
                        System.out.println(Math.abs(random.nextInt() % 11));
                        System.out.println(Math.floorMod(random.nextInt(), 11));
                        return random.nextLong() % 13;
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(new AbsOfHashCodeRule(), code);
        assertThat(findings).extracting(Violation::line).containsExactlyInAnyOrder(4, 5, 9);
        assertThat(findings).filteredOn(item -> item.errorLevel() == ErrorLevel.MINOR)
                .extracting(Violation::line).containsExactly(4, 9);
    }

    @Test
    public void usesBranchDirectionWidthAndReachableValuesForShifts() {
        String code = """
                class Flags {
                    void apply(int x, int y, long word) {
                        if (y >= 32) {
                            int bad = 1 >> y;
                            long allowed = 1L >> y;
                        }
                        if (x < 0) { word <<= x; }
                        if (x == Long.SIZE) { word = word >>> x; }
                        if (Integer.SIZE <= x) { y >>= x; }
                        if (x >= 0 && x < 32) { word = 1 << x; }
                        if (x < 32) { return; }
                        int out = 2 << x;
                    }
                }
                """;
        assertThat(RuleTests.lines(new InvalidShiftDistanceRule(), code)).containsExactlyInAnyOrder(4, 7, 8, 9, 12);
    }

    @Test
    public void rejectsStaleOrInsufficientEvidenceAndShadowedConstants() {
        String code = """
                class Long { static int SIZE = 1; }
                class Flags {
                    int use(int count, int other) {
                        if (count < 0) { count = 0; return 1 << count; }
                        if (other > 12) { return 1 << other; }
                        if (other >= 32) { return 1 << (other & 31); }
                        return 1 << Long.SIZE;
                    }
                }
                """;
        assertThat(RuleTests.lines(new InvalidShiftDistanceRule(), code)).isEmpty();
    }

    @Test
    public void recognizesEquivalentIntegerSumsAndSkipsUnstableReads() {
        String code = """
                class Ranges {
                    volatile int tick;
                    boolean check(String a, String b, int start) {
                        boolean first = a.substring(start, 12).length() + b.length()
                                > b.length() + a.substring(start, 0xC).length();
                        boolean second = a.length() + b.substring(1).length() == b.substring(1).length() + a.length();
                        boolean changed = a.substring(start++, 12).length() + b.length()
                                > b.length() + a.substring(start, 12).length();
                        boolean different = a.length() + 1 == 2 + a.length();
                        boolean overflow = a.length() + 1 == 1L + a.length();
                        boolean concurrent = tick + 1 == 1 + tick;
                        boolean text = a + b == b + a;
                        return Math.random() == Math.random();
                    }
                }
                """;
        assertThat(RuleTests.lines(new IdenticalOperandsRule(), code)).containsExactly(4, 6);
    }

    @Test
    public void recognizesOrderedNaNComparisonsButNotShadowedNames() {
        String code = """
                import static java.lang.Double.*;
                class Range {
                    boolean test(double x) {
                        if (x > NaN) { return true; }
                        if (x <= NaN) { return true; }
                        if (Float.NaN < x) { return true; }
                        return x >= 0.1;
                    }
                    boolean test(double x, int NaN) { return x <= NaN; }
                }
                """;
        assertThat(RuleTests.lines(new FloatingPointEqualityRule(), code)).containsExactly(4, 5, 6);
        assertThat(RuleTests.lines(new FloatingPointEqualityRule(), """
                import static java.lang.Float.*;
                import static limits.Custom.NaN;
                class Check { boolean test(double d) { return d <= NaN; } }
                class Double { static double NaN = 3; }
                class Range { boolean test(double d) { return d <= Double.NaN; } }
                """)).isEmpty();
    }

    @Test
    public void keepsIntegerSignChecksDistinctFromArbitraryComparableResults() {
        String code = """
                class Order {
                    boolean compare(Integer i, String key) {
                        boolean one = i.compareTo(7) == -1;
                        boolean two = i.compareTo(7) >= 1;
                        boolean three = i.compareTo(7) < 1;
                        return key.compareTo("end") == -1;
                    }
                }
                """;
        assertThat(RuleTests.lines(new CompareToEqualsOneRule(), code)).containsExactly(6);
    }
}
