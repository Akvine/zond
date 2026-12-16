package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.logical.DuplicateConditionRule;
import ru.akvine.zond.rules.logical.EqualsOnPossibleNullRule;
import ru.akvine.zond.rules.logical.IgnoredResultRule;
import ru.akvine.zond.rules.logical.IncompatibleTypesRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class ExpressionContractsAccuracyTest {
    @Test
    public void repeatedPredicateNeedsProjectTypeInformation() {
        Rule rule = new DuplicateConditionRule();
        assertThat(rule).isNotInstanceOf(SyntaxRule.class);
        String client = """
                package orders;
                class Check {
                    public boolean valid(String line) {
                        return line.startsWith("A") && line.startsWith("A");
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, client)).containsExactly(4);
        List<SourceFile> project = RuleTests.project(Map.of(
                "orders/Check.java", client,
                "orders/String.java", """
                        package orders;
                        class String {
                            public boolean startsWith(java.lang.String s) { return consume(s); }
                        }
                        """));
        assertThat(project.stream().flatMap(source -> rule.check(source).stream())).isEmpty();
    }

    @Test
    public void arrayRowCannotEqualAnElementOfANamedType() {
        assertThat(RuleTests.lines(new IncompatibleTypesRule(), """
                import java.util.List;
                class Table {
                    private Point[][] rows;
                    public int index(List<Point> values, int[] keys, int index) {
                        values.contains(rows);
                        values.lastIndexOf(new Point[2]);
                        values.remove(rows[keys[index]]);
                        values.indexOf(rows[keys[index]]);
                        return values.indexOf(rows[keys[index]][0]);
                    }
                }
                """)).containsExactly(5, 6, 7, 8);
    }

    @Test
    public void arraysFitTheirSupertypesAndCanBeElementsThemselves() {
        assertThat(RuleTests.lines(new IncompatibleTypesRule(), """
                import java.util.List;
                import java.io.Serializable;
                class Storage<T> {
                    public void check(List<Object> objects, List<Cloneable> copies, List<Serializable> items,
                                      List<byte[]> arrays, List<T> unknown, List<?> values, byte[] payload) {
                        objects.contains(payload);
                        copies.remove(payload);
                        items.indexOf(payload);
                        arrays.lastIndexOf(payload);
                        unknown.indexOf(payload);
                        values.indexOf(payload);
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void customListCanUseAnArrayForItsOwnLookup() {
        assertThat(RuleTests.lines(new IncompatibleTypesRule(), """
                import vendor.List;
                class Consumer {
                    public boolean contains(List<String> vendorList, String[] keys) {
                        return vendorList.contains(keys);
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void repeatedStringTestsAreStableForLocalsAndParameters() {
        assertThat(RuleTests.lines(new DuplicateConditionRule(), """
                class Parser {
                    public boolean accepts(String input, String suffix) {
                        String text = input.trim();
                        if (text.startsWith("/") && text.startsWith("/")) { return true; }
                        if (!input.endsWith(suffix) || !input.endsWith(suffix)) { return false; }
                        if (input.startsWith("/") && input.endsWith("/")) { return true; }
                        return input.contains("x") || input.contains("y");
                    }
                }
                """)).containsExactly(4, 5);
    }

    @Test
    public void repeatingAnOperationNeedNotReadTheSameValue() {
        assertThat(RuleTests.lines(new DuplicateConditionRule(), """
                class Reader {
                    private volatile String latest;
                    public boolean check(String text, StringBuilder mutable, Filter filter) {
                        if (text.startsWith(next()) && text.startsWith(next())) { return true; }
                        if (next().startsWith("/") && next().startsWith("/")) { return false; }
                        if (latest.endsWith("/") || latest.endsWith("/")) { return false; }
                        if (text.contains(mutable) || text.contains(mutable)) { return false; }
                        return filter.startsWith("/") && filter.startsWith("/");
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void propertiesAndEnvironmentLookupsCanReturnNull() {
        assertThat(RuleTests.lines(new EqualsOnPossibleNullRule(), """
                import java.util.Properties;
                class Settings {
                    public boolean enabled(Properties config, boolean feature) {
                        if (feature && System.getProperty("feature.enabled").equals("true")) { return true; }
                        if (System.getenv("PROFILE").equalsIgnoreCase("test")) { return false; }
                        return config.getProperty("choice").equals("first");
                    }
                }
                """)).containsExactly(4, 5, 6);
    }

    @Test
    public void honorsDefaultValuesGuardsAndNonJdkLookups() {
        assertThat(RuleTests.lines(new EqualsOnPossibleNullRule(), """
                import java.util.Properties;
                class Settings {
                    public boolean enabled(Properties config, Registry registry) {
                        if ("on".equals(System.getProperty("feature"))) { return true; }
                        if (System.getProperty("debug", "off").equals("on")) { return true; }
                        if (config.getProperty("color", "blue").equals("blue")) { return true; }
                        if (registry.getProperty("channel").equals("mobile")) { return false; }
                        return System.getenv("NODE") != null && System.getenv("NODE").equals("one");
                    }
                }
                """)).isEmpty();
        assertThat(RuleTests.lines(new EqualsOnPossibleNullRule(), """
                import app.System;
                class Plugin {
                    public boolean testFlag() { return System.getProperty("flag").equals("on"); }
                }
                """)).isEmpty();
    }

    @Test
    public void propertyMustBeAssignedOnTheSameReceiverAndStillPresent() {
        assertThat(RuleTests.lines(new EqualsOnPossibleNullRule(), """
                import java.util.Properties;
                class Settings {
                    public boolean enabled(Properties config, Properties other) {
                        System.setProperty("mode", "fast");
                        if (System.getProperty("mode").equals("fast")) { return true; }
                        config.setProperty("flag", "on");
                        if (other.getProperty("flag").equals("on")) { return true; }
                        config.setProperty("flag", "on");
                        config.clear();
                        if (config.getProperty("flag").equals("on")) { return true; }
                        config.setProperty("flag", "on");
                        return config.getProperty("flag").equals("on");
                    }
                }
                """)).containsExactly(7, 10);
    }

    @Test
    public void arrayCopyReturnsANewArrayAndDoesNotMutateTheInput() {
        assertThat(RuleTests.lines(new IgnoredResultRule(), """
                import java.util.Arrays;
                import static java.util.Arrays.copyOfRange;
                class Bytes {
                    public byte[] payload(byte[] raw, int end) {
                        if (end > 1) { Arrays.copyOf(raw, end - 1); }
                        java.util.Arrays.copyOfRange(raw, 0, end);
                        copyOfRange(raw, 1, end);
                        return Arrays.copyOf(raw, end);
                    }
                }
                """)).containsExactly(5, 6, 7);
    }

    @Test
    public void usedCopiesAndOperationsPerformedForTheirEffectAreNotLost() {
        assertThat(RuleTests.lines(new IgnoredResultRule(), """
                import java.util.Arrays;
                class Bytes {
                    public Object payload(byte[] raw, int end) {
                        java.util.function.Supplier<byte[]> supplier = () -> Arrays.copyOf(raw, end);
                        Arrays.sort(raw);
                        System.arraycopy(raw, 0, raw, 1, end);
                        return switch (end) {
                            case 0 -> Arrays.copyOfRange(raw, 0, 0);
                            default -> supplier.get();
                        };
                    }
                }
                """)).isEmpty();
        assertThat(RuleTests.lines(new IgnoredResultRule(), """
                import app.Arrays;
                class Bytes {
                    public void change(byte[] raw) { Arrays.copyOf(raw, 2); }
                }
                """)).isEmpty();
    }
}
