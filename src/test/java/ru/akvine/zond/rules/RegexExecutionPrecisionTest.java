package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.HiddenRegexInHotMethodRule;
import ru.akvine.zond.rules.performance.RegexInLoopRule;
import ru.akvine.zond.rules.support.RegexCalls;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class RegexExecutionPrecisionTest {
    private static final String CLASS = """
            import java.util.*;
            import java.util.function.*;
            import java.util.regex.*;
            import static java.util.regex.Pattern.compile;
            class Data {
                static final String RX = "[a-z]+";
                static final String SEPARATOR = ",";
                static final Pattern REUSABLE = Pattern.compile(RX);
                public void parse(List<String> rows, String regex) {
                    %s
                }
                public boolean inspect(String value) {return validate(value);}
                public boolean validate(String value) {return value.matches(RX);}
                public String[] split(String row, String separator) {return row.split(separator);}
            }
            """;

    public static List<Violation> scan(Rule rule, String body) {
        return RuleTests.check(rule, CLASS.formatted(body));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for (String row : rows) {row.matches(RX);}",
            "for (String row : rows) {Pattern.matches(regex,row);}",
            "rows.forEach(row -> Pattern.compile(regex, Pattern.CASE_INSENSITIVE).matcher(row).find());",
            "rows.forEach(row -> compile(RX));",
            "rows.stream().map(Pattern::compile).toList();",
            "new ArrayList<>(rows).sort(Comparator.comparing(row -> row.matches(RX)));",
            "rows.stream().map(row -> row.splitWithDelimiters(RX, 2)).toList();",
            "rows.stream().map(row -> row.replaceFirst(RX, \"\")).sorted().findFirst();",
            "rows.stream().filter(row -> row.matches(RX)).count();",
            "Function<String,Boolean> f = row -> row.matches(RX); rows.forEach(f::apply);",
            "rows.stream().collect(java.util.stream.Collectors.groupingBy(row -> row.matches(regex)));",
            "for (int i=0; i<rows.size(); i++) {if (i==1 || i==3) {rows.get(i).matches(RX);}}"
    })
    public void repeatedCompilationOnTheDirectPath(String body) {
        assertThat(scan(new RegexInLoopRule(), body)).hasSize(1);
        assertThat(scan(new HiddenRegexInHotMethodRule(), body)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for (String row : rows) {row.matches(RX); break;}",
            "for (String row : rows) {Pattern.matches(regex,row); return;}",
            "for (String row : rows) {Supplier<Boolean> f=()->row.matches(RX);}",
            "for (String row : rows) {if (false) {row.matches(RX);}}",
            "for (String row : rows) {REUSABLE.matcher(row).replaceAll(RX);}",
            "for (String row : rows) {REUSABLE.split(\"abc\", 3);}",
            "for (String row : rows) {row.split(SEPARATOR);}",
            "for (String row : rows) {row.splitWithDelimiters(\"\\\\|\", 2);}",
            "for (int i=0; i<rows.size(); i++) {if (i==1) {rows.get(i).matches(RX);}}",
            "rows.stream().map(row -> row.matches(RX)).limit(1).toList();",
            "rows.stream().map(row -> row.matches(RX)).count();",
            "rows.stream().map(Pattern::compile).count();",
            "rows.stream().map(this::validate).findFirst();",
            "Function<String,Boolean> f = this::inspect; rows.stream().map(f).count();",
            "rows.stream().map(this::inspect);"
    })
    public void respectsOneShotAndDeferredWork(String body) {
        assertThat(scan(new RegexInLoopRule(), body)).isEmpty();
        assertThat(scan(new HiddenRegexInHotMethodRule(), body)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "rows.stream().map(this::inspect).toList();",
            "Function<String,Boolean> f=this::validate; rows.stream().map(f).toList();",
            "rows.sort(Comparator.comparing(this::validate));",
            "for (String row : rows) {inspect(row);}",
            "rows.stream().map(row -> inspect(row)).sorted().findFirst();",
            "rows.stream().map(this::validate).filter(Boolean::booleanValue).count();"
    })
    public void followsExecutedReferencesAndDelegatingHelpers(String body) {
        assertThat(scan(new HiddenRegexInHotMethodRule(), body)).singleElement().satisfies(finding ->
                assertThat(finding.message()).contains("Data.parse", "validate").doesNotContain("[a-z]+"));
    }

    @Test
    public void knownFastSeparatorsAndSurrogatePairsFollowStringSplit() {
        for (String simple : List.of(";", "é", "ы", "\\|", "\\.", "\\-", "\\\\")) {
            assertThat(RegexCalls.splitsWithoutRegex(simple)).as(simple).isTrue();
        }
        for (String regex : List.of(".", "*", "", "^", "$", "\\s", "\\1", "ab", "😀",
                String.valueOf(Character.MIN_HIGH_SURROGATE), "\\" + Character.MAX_LOW_SURROGATE)) {
            assertThat(RegexCalls.splitsWithoutRegex(regex)).as(regex).isFalse();
        }
    }

    @Test
    public void usesTheActualSeparatorOfTheRepeatedCall() {
        String body = "split(\"head\", RX); for (String row:rows) {split(row, SEPARATOR);}";
        assertThat(scan(new HiddenRegexInHotMethodRule(), body)).isEmpty();
        assertThat(scan(new HiddenRegexInHotMethodRule(), body.replace("row, SEPARATOR", "row, RX"))).hasSize(1);
        assertThat(scan(new HiddenRegexInHotMethodRule(), body.replace("row, SEPARATOR", "row, regex")))
                .singleElement().extracting(Violation::confidence).isEqualTo(Confidence.SUSPICION);
    }

    @Test
    public void keepsUserMethodsAndMatcherOperationsOutOfTheStringContract() {
        String code = """
                class Pattern {
                    public static boolean matches(String regex, String text) {return false;}
                    public static Pattern compile(String text) {return new Pattern();}
                    public String[] split(String text) {return new String[]{text};}
                }
                class Validator {
                    public boolean matches(String word) {return false;}
                    public void apply(List<String> data, Validator other) {
                        for (String word:data) {
                            other.matches("hidden");
                            Pattern.compile("hidden");
                            Pattern.matches("hidden", word);
                            new Pattern().split("hidden");
                        }
                    }
                }
                """;
        assertThat(RuleTests.check(new RegexInLoopRule(), code)).isEmpty();
    }

    @Test
    public void plainReplacementAdvicePreservesTheNumberOfReplacementsAndBackReferences() {
        String source = "for(String row : rows) {row.replaceAll(\"sensitiveMarker\", \"_\");}";
        assertThat(scan(new RegexInLoopRule(), source)).singleElement().satisfies(finding ->
                assertThat(finding.message()).contains("String.replace(").doesNotContain("sensitiveMarker"));
        for (String operation : List.of(source.replace("replaceAll", "replaceFirst"), source.replace("_", "$0"))) {
            assertThat(scan(new RegexInLoopRule(), operation)).singleElement().satisfies(finding ->
                    assertThat(finding.message()).doesNotContain("String.replace(", "sensitiveMarker", "$0"));
        }
    }

    @Test
    public void preparesDifferentRulesOnceAndUsesTheStoredPatternsForSearch() {
        String body = """
                import java.util.*;
                import java.util.regex.*;
                class Checks {
                    private Pattern cached;
                    public void configure(String rule) {this.cached = Pattern.compile(rule.trim());}
                    public boolean valid(String text) {return cached.matcher(text).find();}
                    public void load(List<Checks> validators, List<String> rules) {
                        for (int i=0; i<validators.size(); i++) {validators.get(i).configure(rules.get(i));}
                        List<Pattern> compiled=rules.stream().map(Pattern::compile).toList();
                        List<Pattern> copy=new ArrayList<>();
                        for (String pattern : rules) {copy.add(Pattern.compile(pattern));}
                    }
                }
                """;
        assertThat(RuleTests.check(new RegexInLoopRule(), body)).isEmpty();
        assertThat(RuleTests.check(new HiddenRegexInHotMethodRule(), body)).isEmpty();
        assertThat(RuleTests.check(new RegexInLoopRule(), body.replace("compile(pattern)", "compile(\"[a-z]+\")")))
                .hasSize(1);
    }

    @Test
    public void repeatedHelperCanUseADifferentPatternOnEveryRow() {
        Map<String, String> files = Map.of("Caller.java", """
                class Caller {
                    public void read(List<String> patterns, Match helper) {
                        for (String pattern : patterns) {helper.match("word", pattern);}
                    }
                }
                """, "Match.java", """
                class Match {public boolean match(String text, String rule) {return text.matches(rule);}}
                """);
        assertThat(RuleTests.checkProject(new HiddenRegexInHotMethodRule(), files)).singleElement().satisfies(finding -> {
            assertThat(finding.confidence()).isEqualTo(Confidence.SUSPICION);
            assertThat(finding.message()).doesNotContain("static final");
        });
    }
}
