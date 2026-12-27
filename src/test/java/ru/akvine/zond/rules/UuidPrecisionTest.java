package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.InvalidUuidLiteralRule;
import ru.akvine.zond.rules.logical.UuidEpochMillisRangeRule;
import ru.akvine.zond.rules.logical.UuidEpochMillisUnitRule;
import ru.akvine.zond.rules.logical.UuidTimeAccessRule;
import ru.akvine.zond.rules.logical.UuidTimeConversionRule;
import ru.akvine.zond.rules.logical.UuidVersionComparisonRule;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class UuidPrecisionTest {
    private static final String V1 = "f18a86e0-96d2-11ef-9c6a-b73ca6b08045";
    private static final String V7 = "019065f6-ee16-7f6d-8be8-e81b8dfbb841";

    @Test
    public void verifiesBothTimeLayoutsOnTheJdk() {
        UUID modern = UUID.fromString(V7);
        UUID legacy = UUID.fromString(V1);
        assertThat(modern.version()).isEqualTo(7);
        assertThat(legacy.version()).isEqualTo(1);
        assertThat(modern.variant()).isEqualTo(2);
        assertThatThrownBy(modern::timestamp).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(modern::clockSequence).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(modern::node).isInstanceOf(UnsupportedOperationException.class);
        assertThat(Instant.ofEpochMilli(modern.getMostSignificantBits() >>> 16))
                .isEqualTo(Instant.ofEpochMilli(0x019065f6ee16L));
        assertThat(Instant.ofEpochMilli((legacy.timestamp() - 0x01b21dd213814000L) / 10_000L))
                .isBetween(Instant.parse("2024-01-01T00:00:00Z"), Instant.parse("2025-01-01T00:00:00Z"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"timestamp", "clockSequence", "node"})
    public void followsRealFactoriesFinalFieldsAndSimpleLocalWrappers(String property) {
        ScanContext context = sample("""
                import java.util.UUID;
                import com.github.f4b6a3.uuid.UuidCreator;
                import com.fasterxml.uuid.Generators;
                import static java.util.UUID.randomUUID;
                class Invoice {
                    private final UUID record = UuidCreator.getTimeOrderedEpoch();
                    private UUID legacy() { return UuidCreator.getTimeBased(); }
                    private static UUID create() { return randomUUID(); }
                    public void read() {
                        UUID current = create();
                        UUID alias = current;
                        alias.%1$s();
                        record.%1$s();
                        legacy().%1$s();
                        Generators.timeBasedEpochGenerator().generate().%1$s();
                        Generators.timeBasedGenerator().generate().%1$s();
                        new UUID(0L, 0L).%1$s();
                        new UUID(0x1000L, 0L).%1$s();
                    }
                }
                """.formatted(property));
        assertThat(new UuidTimeAccessRule().checkContext(context)).extracting(Violation::line)
                .containsExactlyInAnyOrder(12, 13, 15, 17);
    }

    @Test
    public void separatesGuardsAliasesAndNonVersionOneBranches() {
        ScanContext context = sample("""
                import java.util.UUID;
                class Example {
                    public void read(UUID id, UUID unrelated) {
                        UUID alias = id;
                        if (alias.version() == 1) { id.timestamp(); }
                        if (alias.version() == 7) { id.timestamp(); }
                        if (alias.version() != 1) { unrelated.timestamp(); }
                        if (alias.version() == 1) { return; }
                        id.node();
                    }
                    public void guarded() {
                        UUID value = UUID.randomUUID();
                        if (value.version() != 1) { return; }
                        value.clockSequence();
                    }
                    public void mutable(UUID replacement) {
                        UUID value = UUID.randomUUID();
                        value = replacement;
                        value.clockSequence();
                    }
                    public void caught() {
                        try { UUID.randomUUID().timestamp(); } catch (UnsupportedOperationException expected) { return; }
                    }
                }
                """);
        assertThat(new UuidTimeAccessRule().checkContext(context)).extracting(Violation::line)
                .containsExactlyInAnyOrder(6, 9);
        assertThat(new UuidVersionComparisonRule().checkContext(context)).isEmpty();
    }

    @Test
    public void ignoresCustomClassesAndUnprovenFactories() {
        ScanContext context = sample("""
                class UUID {
                    public static UUID randomUUID() { return new UUID(); }
                    public static UUID fromString(String value) { return new UUID(); }
                    public long timestamp() { return 0L; }
                    public int version() { return 7; }
                    public boolean check() {
                        fromString("order-123");
                        UUID.randomUUID().timestamp();
                        return UUID.randomUUID().version() == 7;
                    }
                }
                """);
        assertThat(new UuidTimeAccessRule().checkContext(context)).isEmpty();
        assertThat(new UuidVersionComparisonRule().checkContext(context)).isEmpty();
        assertThat(new InvalidUuidLiteralRule().checkContext(context)).isEmpty();
    }

    @Test
    public void comparisonsUseVariantAndVersionSeparately() {
        ScanContext context = sample("""
                import java.util.UUID;
                class Events {
                    public boolean check(UUID other) {
                        UUID fresh = UUID.randomUUID();
                        return fresh.version() == 7
                                || fresh.variant() == 4
                                || 7 == other.version()
                                || 4 == fresh.version()
                                || other.variant() == 0
                                || 16 == other.version()
                                || other.variant() != 3;
                    }
                }
                """);
        assertThat(new UuidVersionComparisonRule().checkContext(context)).extracting(Violation::line)
                .containsExactlyInAnyOrder(5, 6, 10, 11);
    }

    @Test
    public void fromStringAcceptsShortGroupsAndHonoursExplicitHandling() {
        assertThat(UUID.fromString("1-2-3-4-5")).hasToString("00000001-0002-0003-0004-000000000005");
        ScanContext context = sample("""
                import java.util.UUID;
                class Events {
                    public void restore(UUID id) {
                        String compact = id.toString().replace("-", "");
                        UUID.fromString(compact);
                        UUID.fromString("1-2-3-4-5");
                        UUID.fromString("xxxxxxxx-" + "0-0-0-0");
                        try { UUID.fromString("missing"); } catch (IllegalArgumentException expected) { return; }
                    }
                }
                """);
        assertThat(new InvalidUuidLiteralRule().checkContext(context)).extracting(Violation::line)
                .containsExactlyInAnyOrder(5, 7);
    }

    @Test
    public void timestampConversionsAndNewFactoryContracts() {
        ScanContext context = sample("""
                import java.util.UUID;
                import java.time.Instant;
                class Clock {
                    public void read(Instant instant, long unknown) {
                        UUID current = UUID.fromString("%s");
                        long ms = current.getMostSignificantBits() >>> 16;
                        Instant.ofEpochMilli(ms);
                        Instant.ofEpochSecond(ms);
                        Instant.ofEpochMilli(current.getMostSignificantBits());
                        Instant.ofEpochMilli(UUID.fromString("%s").timestamp());
                        UUID.ofEpochMillis(-1L);
                        UUID.ofEpochMillis(0L);
                        UUID.ofEpochMillis((1L << 48) - 1);
                        UUID.ofEpochMillis(1L << 48);
                        UUID.ofEpochMillis(instant.getEpochSecond());
                        UUID.ofEpochMillis(instant.toEpochMilli());
                        UUID.ofEpochMillis(System.nanoTime());
                        UUID.ofEpochMillis(unknown);
                    }
                }
                """.formatted(V7, V1));
        assertThat(new UuidTimeConversionRule().checkContext(context)).extracting(Violation::line)
                .containsExactlyInAnyOrder(8, 9, 10);
        assertThat(new UuidEpochMillisRangeRule().checkContext(context)).extracting(Violation::line)
                .containsExactlyInAnyOrder(11, 14);
        assertThat(new UuidEpochMillisUnitRule().checkContext(context)).extracting(Violation::line)
                .containsExactlyInAnyOrder(15, 17);
    }

    @Test
    public void reversedGuardReportsOnlyTheFailingAccessAndKeepsIndependentComparisons() {
        ScanContext context = sample("""
                import java.util.UUID;
                class Invoice {
                    public long read() {
                        UUID current = UUID.randomUUID();
                        boolean different = current.version() == 1;
                        if (current.version() == 1) { return 0L; }
                        return current.timestamp();
                    }
                }
                """);
        assertThat(new UuidTimeAccessRule().checkContext(context)).extracting(Violation::line).containsExactly(7);
        assertThat(new UuidVersionComparisonRule().checkContext(context)).extracting(Violation::line).containsExactly(5);
    }

    @Test
    public void versionCheckCanUseTheRightHandSideOfAnOrExpression() {
        ScanContext context = sample("""
                import java.util.UUID;
                class Invoice {
                    public boolean test() {
                        UUID event = UUID.randomUUID();
                        return event.version() != 1 || event.node() > 0;
                    }
                }
                """);
        assertThat(new UuidTimeAccessRule().checkContext(context)).isEmpty();
        assertThat(new UuidVersionComparisonRule().checkContext(context)).isEmpty();
    }
}
