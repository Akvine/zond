package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.AlwaysNullDereferenceRule;
import ru.akvine.zond.rules.logical.NullUnboxingRule;
import ru.akvine.zond.services.FindingFilters;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class UnboxingPrecisionTest {
    private static String sample(String statements) {
        return """
                import java.util.*;
                class Checks {
                    public void verify() {
                        %s
                    }
                }
                """.formatted(statements);
    }

    @Test
    public void checksJavaConversionsAgainstActualEvaluation() {
        Integer missing = null;
        Integer boxed = Integer.valueOf(4);
        assertThat(missing == boxed).isFalse();
        assertThat("total " + missing).isEqualTo("total null");
        assertThatThrownBy(() -> Boolean.valueOf(missing == 4)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> Double.valueOf(missing + 1.0)).isInstanceOf(NullPointerException.class);
    }

    @ParameterizedTest
    @CsvSource({"Byte,byte,(byte)4", "Short,short,(short)2", "Integer,int,1", "Long,long,3L",
            "Float,float,0.5F", "Double,double,2.0", "Character,char,(char)65", "Boolean,boolean,false"})
    public void distinguishesPrimitiveConversionsFromReferenceOperations(String box, String type, String literal) {
        AlwaysNullDereferenceRule rule = new AlwaysNullDereferenceRule();
        String start = box + " v = null; ";
        for (String line : List.of(type + " x = v;", type + " x; x = v;", type + " x = (" + type + ") v;",
                "boolean x = v == " + literal + ";", "boolean x = " + literal + " != (v);",
                "boolean x = v == null && v == " + literal + ";", type + "[] arr = {v};",
                type + "[] arr = new " + type + "[1]; arr[0] = v;")) {
            assertThat(RuleTests.lines(rule, sample(start + line))).as(line).containsExactly(4);
            assertThat(RuleTests.lines(rule, sample(start.replace("null", literal) + line))).as(line).isEmpty();
        }
        for (String line : List.of("String s = v + \" items\";", "boolean x = v == null || v == " + literal + ";",
                "boolean x = v != null && v == " + literal + ";", "Object x = v;", box + "[] arr = {v};",
                "boolean x = v == " + box + ".valueOf(" + literal + ");",
                "try { " + type + " x = v; } catch (NullPointerException ignored) { return; }")) {
            assertThat(RuleTests.lines(rule, sample(start + line))).as(line).isEmpty();
        }
        String method = sample("").replace("void verify()", type + " verify()");
        assertThat(RuleTests.lines(rule, method.replace("verify() {", "verify() { " + start + "return v;")))
                .containsExactly(3);
    }

    @ParameterizedTest
    @ValueSource(strings = {"double result = -amount;", "amount++;", "double result = amount * 12;",
            "boolean ok = 0 > amount;", "int[] items = new int[amount];",
            "int[] items = {1,2,3}; int item = items[amount];",
            "Integer rounded = amount == null ? amount : 0;"})
    public void includesPromotionOfNumbersAndArrayIndexes(String code) {
        String source = sample("Integer amount = null; " + code);
        assertThat(RuleTests.lines(new AlwaysNullDereferenceRule(), source)).containsExactly(4);
    }

    @Test
    public void multipleRulesReportTheSameBooleanOnlyOnce(@TempDir Path root) throws IOException {
        String code = sample("Boolean confirmed = null; if (confirmed) { return; }");
        SourceFile source = RuleTests.parse(Files.writeString(root.resolve("Checks.java"), code), code);
        NullUnboxingRule warning = new NullUnboxingRule();
        AlwaysNullDereferenceRule proof = new AlwaysNullDereferenceRule();
        FindingFilters filters = new FindingFilters(ScanOptions.defaults(), List.of(warning, proof));
        ScanContext context = new ScanContext(root, List.of(source), List.of(), List.of());
        List<Violation> issues = new ArrayList<>(warning.checkProject(List.of(source)));
        assertThat(filters.select(issues, context).violations()).hasSize(1);
        issues.addAll(proof.check(source));
        assertThat(filters.select(issues, context).violations()).hasSize(1)
                .allSatisfy(issue -> assertThat(issue.ruleCode()).isEqualTo(proof.code()));
    }

    @Test
    public void usesPrimitiveRecordComponentsButHonorsOverloads() {
        AlwaysNullDereferenceRule rule = new AlwaysNullDereferenceRule();
        String code = sample("Long id = null; Ticket value = new Ticket(id);")
                .replace("class Checks {", "class Checks { public record Ticket(long id) { }");
        assertThat(RuleTests.lines(rule, code)).containsExactly(4);
        assertThat(RuleTests.lines(rule, code.replace("Ticket(long", "Ticket(Long"))).isEmpty();
        String choices = sample("Long n = null; write(n);")
                .replace("class Checks {", "class Checks { public void write(long value) {} public void write(Object value) {}");
        assertThat(RuleTests.lines(rule, choices)).isEmpty();
    }

    @Test
    public void treatsCatchAsRecoveryOnlyWhenItCoversTheEvaluation() {
        AlwaysNullDereferenceRule rule = new AlwaysNullDereferenceRule();
        String code = sample("Integer n = null; try { n += 3; } catch (RuntimeException ex) { return; }");
        assertThat(RuleTests.lines(rule, code)).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("return;", "throw ex;"))).containsExactly(4);
        assertThat(RuleTests.lines(rule, code.replace("RuntimeException", "IllegalStateException"))).containsExactly(4);
        String deferred = sample("Integer n = null; try { Runnable later = () -> { int item = n; }; } "
                + "catch (RuntimeException ex) { return; }");
        assertThat(RuleTests.lines(rule, deferred)).containsExactly(4);
    }

    @Test
    public void usesNumericPromotionAcrossWrapperTypesAndKeepsStringConcatenationSafe() {
        AlwaysNullDereferenceRule rule = new AlwaysNullDereferenceRule();
        String start = "Integer ref = null; ";
        String branch = "Number result = ref == null ? ref : Double.valueOf(0);";
        assertThat(RuleTests.lines(rule, sample(start + branch))).containsExactly(4);
        assertThat(RuleTests.lines(rule, sample(start + branch.replace("Double", "Integer")))).isEmpty();
        assertThat(RuleTests.lines(rule, sample(start + "String result = \"count:\"; result += ref;"))).isEmpty();
    }

    @Test
    public void aDomainFactoryWithTheSameSpellingDoesNotTriggerNumericPromotion() {
        String code = sample("Integer n = null; Object out = n == null ? n : Double.valueOf(0);")
                + "class Double { public static Double valueOf(int n) { return new Double(); } }";
        assertThat(RuleTests.lines(new AlwaysNullDereferenceRule(), code)).isEmpty();
    }
}
