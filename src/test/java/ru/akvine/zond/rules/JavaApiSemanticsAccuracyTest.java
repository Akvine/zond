package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.VariableDeclarator;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.FloatBeforeDoubleCallRule;
import ru.akvine.zond.rules.logical.IntegerDivisionBeforeMultiplyRule;
import ru.akvine.zond.rules.logical.IntegerDivisionRule;
import ru.akvine.zond.rules.logical.RegexMetacharacterLiteralRule;
import ru.akvine.zond.rules.support.LocalTypes;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class JavaApiSemanticsAccuracyTest {
    @Test
    public void propagatesPromotionsThroughNestedMathOverloadsWithoutClasspath() {
        assertThat(types("""
                class Measurement {
                    void scale(float f, double d, long n) {
                        var first = Math.round(f * 1000);
                        var second = StrictMath.round(d * 10);
                        var third = Math.round(n);
                        var peak = Math.max(first + 1, second);
                        var mean = peak / 3.0F;
                        var result = -Math.sqrt(mean) + 1;
                    }
                }
                """)).containsExactly("int", "long", "int", "long", "float", "double");
    }

    @Test
    public void resolvesStaticImportsAndQualifiedNames() {
        assertThat(types("""
                import static java.lang.Math.round;
                class Percentages {
                    void compute(Float f, Double d) {
                        int rounded = round(f);
                        long other = java.lang.StrictMath.round(d);
                        long shifted = other >> 2;
                    }
                }
                """)).containsExactly("int", "long", "long");
    }

    @Test
    public void requiresAProvenOwnerAndApplicableOverload() {
        assertThat(types("""
                import other.Math;
                class Example {
                    void f(double value) {
                        var unknown = Math.round(value);
                        var wrongArity = StrictMath.round(1, 2);
                        var wrongType = StrictMath.round("4");
                        var right = java.lang.Math.round(value);
                    }
                }
                """)).containsExactly("?", "?", "?", "long");
    }

    @Test
    public void localMathAndStaticMethodTakePrecedence() {
        assertThat(types("""
                import static java.lang.Math.round;
                class Example {
                    double round(float n) { return n; }
                    void f(Example Math, float n) {
                        double a = Math.round(n);
                        double b = round(n);
                    }
                }
                """)).containsExactly("?", "?");
    }

    @Test
    public void explicitlyImportedTokenizerSupportsBothStringOverloads() {
        assertThat(types("""
                import java.util.StringTokenizer;
                class Tokens {
                    void read(StringTokenizer tokens, String delimiter) {
                        var key = tokens.nextToken();
                        var value = tokens.nextToken(delimiter).trim();
                        var count = tokens.countTokens();
                        var hasMore = tokens.hasMoreTokens();
                        var invalid = tokens.nextToken(1);
                    }
                }
                """)).containsExactly("String", "String", "int", "boolean", "?");
    }

    @Test
    public void doesNotInferAnUnrelatedTokenizerOrNextElement() {
        assertThat(types("""
                import example.StringTokenizer;
                class Tokens {
                    void read(StringTokenizer tokens, java.util.StringTokenizer jdk) {
                        var key = tokens.nextToken();
                        var item = jdk.nextElement();
                    }
                }
                """)).containsExactly("?", "?");
    }

    @Test
    public void incompleteLocalInitializerDoesNotCauseUnboundedRecursion() {
        assertThat(types("""
                class Incomplete {
                    void compute() {
                        var ratio = Math.round(ratio * 10);
                    }
                }
                """)).containsExactly("?");
    }

    @Test
    public void integerDivisionAfterRoundingLosesFractionBeforeAssignment() {
        assertThat(RuleTests.lines(new IntegerDivisionRule(), """
                class Scale {
                    float round(float ratio) {
                        ratio = Math.round(ratio * 1000) / 1000;
                        ratio = Math.round(ratio * 1000) / 1000f;
                        return ratio;
                    }
                    double scale(double amount, int units) {
                        double rounded = StrictMath.round(amount * units) / units;
                        return units > 0 ? Math.round(amount) / (units + 1) : 0;
                    }
                }
                """)).containsExactlyInAnyOrder(3, 8, 9);
    }

    @Test
    public void typedSizesCountsAndArrayLengthsFlowThroughArithmetic() {
        assertThat(RuleTests.lines(new IntegerDivisionRule(), """
                import java.util.List;
                import java.util.stream.Stream;
                class Estimates {
                    void f(String[] data, List<String> rows, Stream<?> stream, String message) {
                        double a = (rows.size() + 1) / data.length;
                        double b = stream.count() / message.length();
                        double c = (double) stream.count() / data.length;
                    }
                }
                """)).containsExactly(5, 6);
    }

    @Test
    public void refusesUnknownMethodsAndExactIntegerQuotients() {
        assertThat(RuleTests.lines(new IntegerDivisionRule(), """
                class Scale {
                    void f(Scale other, int n) {
                        double part = other.count() / 4;
                        double step = other.size() / 3;
                        double length = other.length / 2;
                        double exact = (2 * 6) / 4;
                        double unchanged = n / -1;
                        double safe = Math.round(n) / 10.0;
                        double broken = n / 0;
                        double zero = 0 / n;
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void integerDivisionBeforeMultiplicationUsesSamePromotionRules() {
        assertThat(RuleTests.lines(new IntegerDivisionBeforeMultiplyRule(), """
                class Estimate {
                    int percent(float value, int total) {
                        int estimated = Math.round(value) / total * 100;
                        int safe = (int) (Math.round(value) / (double) total * 100);
                        return estimated;
                    }
                }
                """)).containsExactly(3);
    }

    @Test
    public void vectorProductsAreComputedBeforeTheDoubleParameterConversion() {
        assertThat(RuleTests.lines(new FloatBeforeDoubleCallRule(), """
                class Plane {
                    private float a, b, c;
                    void normalize() {
                        double norm = Math.sqrt(a * a + b * b + c * c);
                        double safe = Math.sqrt((double) a * a + (double) b * b + (double) c * c);
                        double partial = StrictMath.sqrt((double) a * a + b * b);
                        double ratio = Math.log(a / b);
                    }
                }
                """)).containsExactly(4, 6, 7);
    }

    @Test
    public void avoidsExplicitFloatResultsAndMethodsWithFloatOverloads() {
        assertThat(RuleTests.lines(new FloatBeforeDoubleCallRule(), """
                class Measurements {
                    void f(float a, float b, double c) {
                        double a1 = Math.sqrt((float) (a * b));
                        double b1 = Math.sqrt(a * c);
                        double c1 = Math.abs(a * b);
                        double d1 = Math.max(a / b, 0);
                        double e1 = Math.sqrt(a * 2f);
                        double f1 = Math.sqrt(StrictMath.abs(a * b));
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void omitsShadowedMathFromAnotherProjectSource() {
        List<SourceFile> files = RuleTests.project(Map.of(
                "a/Math.java", "package a; public class Math { public static float sqrt(float f) {return f;} }",
                "a/Use.java", "package a; class Use { double area(float f){return Math.sqrt(f * f);} }"));
        assertThat(files.stream().flatMap(source -> new FloatBeforeDoubleCallRule().check(source).stream())).isEmpty();
    }

    @Test
    public void validatesUnescapedTrailingBackslashAndConstantPatterns() {
        List<Violation> issues = RuleTests.check(new RegexMetacharacterLiteralRule(), """
                import java.util.regex.Pattern;
                class FileNames {
                    static final String BAD = "key" + "[";
                    void sanitize(String name) {
                        name.replaceAll(":/\\\\", "");
                        name.replaceAll(":/\\\\\\\\", "");
                        name.replaceFirst(BAD, "_");
                        name.matches("[a-z");
                        Pattern.compile("(ab");
                        Pattern.matches("x{4,2}", name);
                        name.split("abc)", 2);
                    }
                }
                """);
        assertThat(issues).extracting(Violation::line).containsExactly(5, 7, 8, 9, 10, 11);
        assertThat(issues.getFirst().message()).contains("PatternSyntaxException");
    }

    @Test
    public void recognizesStaticPatternImportsAndStringCallChains() {
        assertThat(RuleTests.lines(new RegexMetacharacterLiteralRule(), """
                import static java.util.regex.Pattern.compile;
                class Parser {
                    void parse(String s) {
                        compile("[0-9");
                        s.trim().split("a[");
                    }
                }
                """)).containsExactly(4, 5);
    }

    @Test
    public void preservesValidRegexLiteralsFlagsAndReplacementText() {
        assertThat(RuleTests.lines(new RegexMetacharacterLiteralRule(), """
                import java.util.regex.Pattern;
                class Parser {
                    void parse(String s, Pattern compiled, String dynamic) {
                        Pattern.compile("(", Pattern.LITERAL);
                        Pattern.compile(Pattern.quote("["));
                        Pattern.compile("(?<digits>\\\\d+)");
                        s.matches(".");
                        s.replaceAll("OK", "[");
                        s.split(dynamic);
                        s.split("\\\\.");
                        compiled.split("[");
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void avoidsNamesakesAndReassignedPatterns() {
        assertThat(RuleTests.lines(new RegexMetacharacterLiteralRule(), """
                import custom.Pattern;
                class Parser {
                    void parse(String s, Parser other) {
                        String pattern = "[";
                        pattern = "valid";
                        s.matches(pattern);
                        Pattern.compile("(");
                        other.replaceAll("[", "ok");
                        other.split(".");
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void doesNotFlagIntentionalFailuresInRegexTests() {
        assertThat(RuleTests.lines(new RegexMetacharacterLiteralRule(), """
                import java.util.regex.Pattern;
                class Parser {
                    @Test void test() {
                        assertThrows(PatternSyntaxException.class, () -> Pattern.compile("("));
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void doesNotAssumeIntegerSizeForProjectClasses() {
        assertThat(RuleTests.lines(new IntegerDivisionRule(), """
                class Sizing {
                    static class List { double size() {return 1.5;} }
                    void f(List local, geometry.List custom, int width) {
                        double a = local.size() / width;
                        double b = custom.size() / width;
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void reusesIntermediateTypesWhenTheSameInitializerIsReadTwice() {
        StringBuilder source = new StringBuilder("class T { void f(double value) { var v0 = Math.round(value); ");
        for (int index = 1; index <= 25; index++) {
            String previous = "v" + (index - 1);
            source.append("var v").append(index).append(" = Math.max(").append(previous)
                    .append(", ").append(previous).append("); ");
        }
        source.append("} }");
        assertThat(types(source.toString())).hasSize(26).containsOnly("long");
    }

    public List<String> types(String source) {
        SourceFile file = RuleTests.parse(Path.of("Sample.java"), source);
        return file.nodesOf(VariableDeclarator.class).stream()
                .flatMap(variable -> variable.getInitializer().stream())
                .map(initializer -> LocalTypes.typeOf(initializer).orElse("?")).toList();
    }
}
