package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.NullUnboxingRule;

import static org.assertj.core.api.Assertions.assertThat;

public class BooleanFlowPrecisionTest {
    @Test
    public void builderChecksMayBeFollowedByOtherValidationsButNotWritesOrArbitraryCalls() {
        String source = """
                import org.apache.commons.lang3.Validate;
                class Builder {
                    Boolean enabled;
                    void build(Object key) {
                        Validate.notNull(enabled, "enabled");
                        Validate.notNull(key, "key");
                        if (!enabled) {}
                    }
                }
                """;
        assertThat(RuleTests.check(new NullUnboxingRule(), source)).isEmpty();
        assertThat(RuleTests.check(new NullUnboxingRule(),
                source.replace("if (!enabled) {}", "if (!enabled && key == null) { throw new IllegalStateException(); } if (enabled) {}")))
                .isEmpty();
        assertThat(RuleTests.lines(new NullUnboxingRule(), source.replace("if (!enabled)", "enabled = null; if (!enabled)")))
                .containsExactly(7);
        assertThat(RuleTests.lines(new NullUnboxingRule(), source.replace("if (!enabled)", "refresh(); if (!enabled)")))
                .containsExactly(7);
        assertThat(RuleTests.lines(new NullUnboxingRule(), source.replace("org.apache.commons.lang3", "custom")))
                .containsExactly(7);
    }

    @Test
    public void acceptsTheSameFieldButNotAShadowedParameter() {
        String source = """
                class Flags {
                    private Boolean flag;
                    String text() { return this.flag != null ? (flag ? "yes" : "no") : "?"; }
                    boolean shadow(Boolean flag) { return this.flag != null && flag; }
                }
                """;
        assertThat(RuleTests.lines(new NullUnboxingRule(), source)).containsExactly(4);
    }

    @Test
    public void followsUnconditionalBlocksButRejectsSkippedAndNullableDefaults() {
        String source = """
                class Parameters {
                    public void use(Boolean first, Boolean second, Boolean third, boolean check) {
                        {
                            if (Objects.isNull(first)) { first = false; }
                            if (check) { if (Objects.isNull(second)) { second = false; } }
                            if (third == null) { third = UNKNOWN; }
                        }
                        if (first) {}
                        if (second) {}
                        if (third) {}
                    }
                }
                """;
        assertThat(RuleTests.lines(new NullUnboxingRule(), source)).containsExactly(9, 10);
    }

    @Test
    public void checksPrivateForwardersAndDoesNotAssumeParametersStayUnchanged() {
        String source = """
                class Flags {
                    public void entry() { forward(false); }
                    private void forward(Boolean arg) { use(arg); }
                    private void use(Boolean flag) { if (!flag) {} }
                }
                """;
        assertThat(RuleTests.check(new NullUnboxingRule(), source)).isEmpty();
        assertThat(RuleTests.lines(new NullUnboxingRule(), source.replace("use(arg)", "arg = null; use(arg)")))
                .containsExactly(4);
        assertThat(RuleTests.lines(new NullUnboxingRule(), source.replace("if (!flag)", "flag = null; if (!flag)")))
                .containsExactly(4);
        assertThat(RuleTests.lines(new NullUnboxingRule(), source.replace("use(arg)", "use(arg); use(null)")))
                .containsExactly(4);
    }

    @Test
    public void verifiesTheTakingBranchAndTracksOverwritesAfterDefaulting() {
        String source = """
                class Flags {
                    static final Boolean DEFAULT = false;
                    void use(Boolean first, Boolean second, Boolean third, Boolean other) {
                        if (Objects.isNull(first)) { first = DEFAULT; }
                        if (first) {}
                        if (second != null) { second = DEFAULT; }
                        if (second) {}
                        if (third == null) { third = false; }
                        third = other;
                        if (third) {}
                    }
                }
                """;
        assertThat(RuleTests.lines(new NullUnboxingRule(), source)).containsExactly(7, 10);
    }

    @Test
    public void unboxingBeforeTheDefaultOrOnTheNullPathRemainsVisible() {
        String source = """
                class Flags {
                    void run(@Nullable Boolean first, Boolean next, boolean mode) {
                        if (mode && first) {}
                        if (first == null) { first = false; }
                        if (next == null && next) {}
                    }
                    void nullableFallback(Boolean flag, Boolean other) {
                        if (flag == null) { flag = other; }
                        if (flag) {}
                    }
                }
                """;
        assertThat(RuleTests.lines(new NullUnboxingRule(), source)).containsExactly(3, 5, 9);
    }

    @Test
    public void followsADelegatedResultAndRejectsAnAlternativeNullableImplementation() {
        String source = """
                interface FlagStore { Boolean add(String key); }
                class Memory implements FlagStore {
                    final Backend backend = new Backend();
                    public Boolean add(String key) { return backend.put(key); }
                }
                final class Backend {
                    public Boolean put(String key) {
                        return lookup(key) == null ? Boolean.TRUE : Boolean.FALSE;
                    }
                }
                class Use {
                    final FlagStore store;
                    Use(FlagStore store) { this.store = store; }
                    void apply(String key) {
                        Boolean saved = store.add(key);
                        if (!saved) { throw new IllegalStateException(); }
                    }
                }
                """;
        assertThat(RuleTests.check(new NullUnboxingRule(), source)).isEmpty();
        assertThat(RuleTests.lines(new NullUnboxingRule(), source.replace("Boolean.FALSE", "null"))).containsExactly(16);
        assertThat(RuleTests.lines(new NullUnboxingRule(), source
                + "class Other implements FlagStore { public Boolean add(String key) { return null; } }"))
                .containsExactly(16);
    }

    @Test
    public void distinguishesLocalCallsFromOverridableEntryPoints() {
        String source = """
                class Transform {
                    static final Boolean OFF = false;
                    public void apply(Boolean flag, boolean mode) {
                        if (Objects.isNull(flag)) { flag = OFF; }
                        if (mode) { flag = false; }
                        use(flag);
                        extend(flag);
                    }
                    private void use(Boolean input) { if (!input) {} }
                    protected void extend(Boolean input) { if (!input) {} }
                }
                """;
        assertThat(RuleTests.check(new NullUnboxingRule(), source)).singleElement().satisfies(item -> {
            assertThat(item.line()).isEqualTo(10);
            assertThat(item.confidence()).isEqualTo(Confidence.SUSPICION);
            assertThat(item.message()).contains("внешних наследников");
        });
        assertThat(RuleTests.check(new NullUnboxingRule(), source.replace("use(flag)", "use(null)")))
                .extracting(Violation::line).containsExactly(9, 10);
    }
}
