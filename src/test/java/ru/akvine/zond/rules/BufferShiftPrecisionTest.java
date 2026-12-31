package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.BufferPrependInLoopRule;
import ru.akvine.zond.rules.performance.ShrinkingCopyRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class BufferShiftPrecisionTest {
    private static final String PROGRAM = """
            import java.util.*;
            import java.util.function.*;
            class Editor {
                public void change(StringBuilder data, StringBuffer text, List<Integer> positions,
                                   Map<Integer, Character> symbols, int n) {
                    %s
                }

                public void apply(StringBuilder x, boolean enabled) {
                    if (enabled) {
                        x.deleteCharAt(1);
                    }
                }
            }
            """;

    public static List<Violation> insertions(String body) {
        return RuleTests.check(new BufferPrependInLoopRule(), PROGRAM.formatted(body));
    }

    public static List<Violation> removals(String body) {
        return RuleTests.check(new ShrinkingCopyRule(), PROGRAM.formatted(body));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for (int i=0; i<n; i++) { data.insert(1, 'a'); }",
            "int p=data.length(); for (int i=0; i<n; i++) { data.insert(p,'+'); }",
            "int p=data.length(); for (int i=0; i<n; i++) { int k=p-1; data.insert(k,'+'); }",
            "for (int i=0; i<n; i++) { data.insert(i,'a'); }",
            "positions.forEach(i -> text.insert(text.length()/2, 'a'));",
            "positions.forEach(i -> text.insert(1, \"abc\", 1, 3));",
            "for (int i=0; i<n; i++) { text.replace(i, i+1, \"xy\"); }",
            "for (int i=0; i<n; i++) { int k=text.length()/2; text.replace(k, k, \"xy\"); }",
            "for (int i=0; i<n; i++) { text.insert(0,\"xy\"); text.deleteCharAt(text.length()-1); }",
            "StringBuilder out=new StringBuilder(); int p=0; for (int k : positions) { out.insert(p++,\"ab\"); }",
            "Consumer<Integer> edit=i -> data.insert(1, 'x'); positions.forEach(edit);"
    })
    public void detectsGrowthBeforeAnExistingSuffix(String code) {
        assertThat(insertions(code)).singleElement().satisfies(issue -> {
            assertThat(issue.ruleCode()).isEqualTo("jr:722");
            assertThat(issue.message()).contains("O(N²)");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "while (data.length()>4) { data.deleteCharAt(data.length() >> 2); }",
            "while (text.length()>4) { text.deleteCharAt(text.length() / 2); }",
            "for (int i=0; i<n; i++) { text.replace(i, i+1, \"\"); }",
            "for (int i=0; i<n; i++) { data.delete(i, 2+i); }",
            "for (int i=0; i<n; i++) { StringBuilder b=data; b.delete(2, 4); }",
            "for (int i=text.length()-1; i>=0; --i) { if ((i & 1)==0) { text.deleteCharAt(i); } }",
            "positions.stream().map(i -> data.deleteCharAt(2)).toList();",
            "positions.forEach(i -> apply(data, true));"
    })
    public void detectsSmallCutsAndConditionalReverseTraversal(String code) {
        assertThat(removals(code)).singleElement().satisfies(issue -> {
            assertThat(issue.ruleCode()).isEqualTo("jr:1309");
            assertThat(issue.message()).contains("O(N²)");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "symbols.forEach((key, value) -> data.insert((int) key, value));",
            "for (int i=0; i<positions.size(); i++) { data.deleteCharAt(positions.get(i)-i); }"
    })
    public void distinguishesUnknownLayoutFromProvenPrefix(String code) {
        List<Violation> warnings = code.contains("insert") ? insertions(code) : removals(code);
        assertThat(warnings).singleElement().satisfies(issue -> {
            assertThat(issue.confidence()).isEqualTo(Confidence.SUSPICION);
            assertThat(issue.message()).contains("индекс").doesNotContain("positions.get");
            assertThat(issue.steps()).isNullOrEmpty();
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for (int i=0; i<n; i++) { int p=data.length(); data.insert(p-1, 'a'); }",
            "for (int i=0; i<n; i++) { int p=data.length()-2; data.delete(p, p+1); }",
            "for (int i=0; i<n; i++) { int p=text.length()-2; text.replace(p, p+1, \"xy\"); }",
            "for (int i=0; i<n; i++) { data.replace(i, i+1, \"x\"); }",
            "for (int i=0; i<n; i++) { data.insert(1, \"abc\", 1, 1); }",
            "while (data.length()>4) { data.delete(0, data.length()/2); }",
            "for (int i=text.length()-1; i>=0; i--) { text.deleteCharAt(i); }",
            "StringBuilder out=new StringBuilder(n); int i=0; while (i<n) { out.insert(i,'a'); i++; }",
            "StringBuffer out=new StringBuffer(); int k=0; for (int x : positions) { out.insert(k++,'a'); }",
            "StringBuilder out=new StringBuilder(); int k=0; for (int x : positions) { out.insert(k,'a'); k++; }",
            "for (int i : positions) { StringBuffer tmp=text; tmp.setLength(1); text.insert(0, 'x'); }",
            "for (int i : positions) { data.insert(0, 'x'); data.setLength(0); }",
            "positions.stream().map(i -> text.deleteCharAt(2)).count();",
            "positions.stream().limit(2).forEach(i -> data.insert(1, 'a'));",
            "Map.of(1, 'a', 2, 'b').forEach((key, value) -> data.insert((int) key, value));",
            "Consumer<Integer> unused=i -> data.insert(0,'a');",
            "for (int i : positions) { apply(data, false); }",
            "for (int i : positions) { apply(data, true); break; }"
    })
    public void skipsFixedTailsTruncationUnchangedWidthAndOneOffEdits(String code) {
        assertThat(insertions(code)).isEmpty();
        assertThat(removals(code)).isEmpty();
    }

    @Test
    public void tracesTheBufferAcrossFilesAndRespectsResetsInTheCallee() {
        Map<String, String> files = Map.of("Input.java", """
                import java.util.*;
                class Input {
                    public void run(StringBuilder data, List<Integer> items) {
                        for (int i : items) {
                            Edit.forward(data);
                            Edit.reset(new StringBuilder());
                        }
                    }
                }
                """, "Edit.java", """
                class Edit {
                    public static void forward(StringBuilder data) {
                        write(data);
                    }
                    public static void write(StringBuilder text) {
                        text.insert(0, '+');
                    }
                    public static void reset(StringBuilder scratch) {
                        scratch.setLength(1);
                        scratch.insert(0, 'x');
                    }
                }
                """);
        BufferPrependInLoopRule rule = new BufferPrependInLoopRule();
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(RuleTests.checkProject(rule, files)).singleElement().satisfies(issue -> {
            assertThat(issue.steps()).extracting(Violation.Step::line).containsExactly(3, 4, 5, 3, 6);
            assertThat(issue.file().toString()).endsWith("Edit.java");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"out.setLength(0); out.insert(0,'a');", "out.insert(0,'b'); out.setLength(0);",
            "out.setLength(2); out.deleteCharAt(0);"})
    public void helperReusingTheSameScratchBufferDoesNotAccumulateText(String edit) {
        String source = """
                class Edit {
                    public void process(StringBuilder out, int n) {
                        for (int i=0; i<n; i++) {
                            edit(out);
                        }
                    }
                    public void edit(StringBuilder out) { %s }
                }
                """.formatted(edit);
        assertThat(RuleTests.check(new BufferPrependInLoopRule(), source)).isEmpty();
        assertThat(RuleTests.check(new ShrinkingCopyRule(), source)).isEmpty();
    }

    @Test
    public void sameResultHasDifferentTransferCostForFrozenAndCurrentEnd() {
        for (int n : new int[]{32, 128}) {
            StringBuilder first = new StringBuilder("prefix");
            StringBuilder second = new StringBuilder(first);
            long shifted = 0;
            int fixed = first.length();
            for (int i = 0; i < n; i++) {
                shifted += first.length() - fixed;
                first.insert(fixed, 'x');
                second.insert(second.length(), 'x');
            }
            assertThat(first.toString()).isEqualTo(second.toString());
            assertThat(shifted).isEqualTo((long) n * (n - 1) / 2);
        }
    }
}
