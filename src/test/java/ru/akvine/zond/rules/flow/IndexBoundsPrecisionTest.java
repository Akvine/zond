package ru.akvine.zond.rules.flow;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;

import static org.assertj.core.api.Assertions.assertThat;

public class IndexBoundsPrecisionTest {
    @Test
    public void checksRealSpansAndKeepsTheOriginalDiagnosticConfidence() {
        ArrayAccessExpr access = StaticJavaParser.parseExpression("values[i]").asArrayAccessExpr();
        IntegralRange gap = IntegralRange.of(-2, 1, false).excluding(0);
        FlowAnalysis.Finding outside = IndexBounds.violation(FlowValue.number(gap), 1, access).orElseThrow();
        assertThat(outside.confidence()).isEqualTo(Confidence.CONFIRMED);
        assertThat(outside.node()).isSameAs(access);
        assertThat(outside.message()).contains("массива длины 1");
        assertThat(IndexBounds.violation(FlowValue.number(gap), 2, access)).isEmpty();

        MethodCallExpr get = StaticJavaParser.parseExpression("list.get(i)").asMethodCallExpr();
        FlowAnalysis.Finding possible = IndexBounds.violation(FlowValue.number(0, 3), 3, get).orElseThrow();
        assertThat(possible.kind()).isEqualTo(FlowAnalysis.Kind.INDEX_OUT_OF_BOUNDS);
        assertThat(possible.message()).contains("длина списка - 3");
        assertThat(possible.confidence()).isNull();
        assertThat(IndexBounds.violation(FlowValue.number(0, 2), 3, get)).isEmpty();
    }

    @Test
    public void emptyArrayIsAlwaysOutOfBoundsWhileUnknownLengthOnlyProvesNegativeIndices() {
        NameExpr index = new NameExpr("i");
        assertThat(IndexBounds.violation(FlowValue.number(0, 0), 0, index).orElseThrow().confidence())
                .isEqualTo(Confidence.CONFIRMED);
        assertThat(IndexBounds.violation(FlowValue.number(0, 0), FlowValue.NO_LENGTH, index)).isEmpty();
        assertThat(IndexBounds.violation(FlowValue.number(-4, -1), FlowValue.NO_LENGTH, index)
                .orElseThrow().message()).contains("всегда отрицательный");
        assertThat(IndexBounds.violation(FlowValue.unknown(), 2, index)).isEmpty();
        for (String type : List.of("byte", "short", "char", "int", "long")) {
            assertThat(IndexBounds.violation(FlowValue.number(IntegralRange.type(type)), 2, index)).isEmpty();
        }
    }

    @Test
    public void summaryAndDiagnosticPassesComputeTheSameReturnValue() {
        MethodDeclaration method = StaticJavaParser.parse("""
                class Example {
                    public int read() {
                        int[] values = new int[1];
                        int unused = values[1];
                        return 7;
                    }
                }
                """).findFirst(MethodDeclaration.class).orElseThrow();
        FlowInterpreter summary = new FlowInterpreter(call -> Optional.empty(), false);
        FlowInterpreter diagnostic = new FlowInterpreter(call -> Optional.empty(), true);
        FlowValue returned = summary.run(method, Map.of()).returned();
        assertThat(returned.isConstant(7)).isTrue();
        assertThat(diagnostic.run(method, Map.of()).returned()).isEqualTo(returned);
        assertThat(summary.findings()).isEmpty();
        assertThat(diagnostic.findings()).extracting(FlowAnalysis.Finding::kind)
                .containsExactly(FlowAnalysis.Kind.INDEX_OUT_OF_BOUNDS);
    }

    @Test
    public void earlyReturnRequiresTheSameReceiverAndNeedleForStringAndCharSearches() {
        assertThat(unchecked("""
                if (!text.contains(".")) { return ""; }
                return text.substring(text.lastIndexOf('.'));
                """)).isFalse();
        assertThat(unchecked("""
                if (!text.contains("/")) { return ""; }
                return text.substring(text.lastIndexOf('.'));
                """)).isTrue();
        assertThat(unchecked("""
                if (!other.contains(".")) { return ""; }
                return text.substring(text.indexOf('.'));
                """)).isTrue();
    }

    @Test
    public void verifiesReceiverNeedleAndSelectedBranchForMembershipTests() {
        assertThat(unchecked("""
                if (other.contains("/")) { return text.substring(text.indexOf('.')); }
                return "";
                """)).isTrue();
        assertThat(unchecked("""
                if (other.contains(".")) { return text.substring(text.indexOf('.')); }
                return "";
                """)).isTrue();
        assertThat(unchecked("""
                if (text.contains("/")) { return text.substring(text.indexOf('.')); }
                return "";
                """)).isTrue();
        assertThat(unchecked("""
                if (!text.contains(".")) { return text.substring(text.indexOf('.')); }
                return "";
                """)).isTrue();
        assertThat(unchecked("""
                if (text.contains(".")) { return ""; }
                return text.substring(text.indexOf('.'));
                """)).isTrue();
        assertThat(unchecked("""
                if (!text.contains(".")) { return ""; }
                else { return text.substring(text.indexOf('.')); }
                """)).isFalse();
        assertThat(unchecked("""
                return text.contains(".") ? text.substring(text.indexOf('.', 8)) : "";
                """)).isTrue();
        assertThat(unchecked("""
                return text.startsWith("http://") ? text.substring(text.indexOf(':')) : "";
                """)).isFalse();
    }

    @Test
    public void shortCircuitAndRepeatedSearchRequireProofOnEveryPath() {
        assertThat(unchecked("""
                if (text.contains(".") || other.isEmpty()) { return text.substring(text.indexOf('.')); }
                return "";
                """)).isTrue();
        assertThat(unchecked("""
                boolean valid = !text.contains(".") || !text.substring(text.indexOf('.')).isEmpty();
                return "";
                """)).isFalse();
        assertThat(unchecked("""
                boolean valid = text.contains(".") || !text.substring(text.indexOf('.')).isEmpty();
                return "";
                """)).isTrue();
        assertThat(unchecked("""
                return text.indexOf(".") == -1 ? text.substring(text.lastIndexOf('.')) : "";
                """)).isTrue();
        assertThat(unchecked("""
                return -1 == text.indexOf(".") ? "" : text.substring(text.lastIndexOf('.'));
                """)).isFalse();
        assertThat(unchecked("""
                return text.indexOf("/") >= 0 ? text.substring(text.lastIndexOf('.')) : "";
                """)).isTrue();
    }

    @Test
    public void rejectsUnrelatedFlagsPredicatesAndNegativeStreamFilters() {
        assertThat(unchecked("""
                int pos = other.indexOf('.');
                boolean found = pos >= 0;
                return found ? text.substring(text.indexOf('.')) : "";
                """)).isTrue();
        assertThat(unchecked("""
                if (hasMarker(other)) { return text.substring(text.indexOf('?')); }
                return "";
                """)).isTrue();
        assertThat(unchecked("""
                lines.filter(line -> !line.contains("=")).forEach(line -> use(line.substring(line.indexOf('='))));
                return "";
                """)).isTrue();
        assertThat(unchecked("""
                lines.filter(s -> s.contains("=")).forEach(line -> use(line.substring(line.indexOf('='))));
                return "";
                """)).isFalse();
    }

    @Test
    public void interpreterReportsOnlyBranchesWhereTheDelimiterIsNotGuaranteed() {
        MethodDeclaration method = StaticJavaParser.parse("""
                class Example {
                    public String parse(String text, String other) {
                        if (other.contains("/")) { return text.substring(text.indexOf('.')); }
                        if (!text.contains(".")) { return text.substring(text.indexOf('.')); }
                        return text.substring(text.indexOf('.'));
                    }
                }
                """).findFirst(MethodDeclaration.class).orElseThrow();
        FlowInterpreter interpreter = new FlowInterpreter(call -> Optional.empty(), true);
        interpreter.run(method, Map.of());
        assertThat(interpreter.findings()).filteredOn(issue -> issue.kind() == FlowAnalysis.Kind.INDEX_OUT_OF_BOUNDS)
                .extracting(issue -> issue.node().getBegin().orElseThrow().line)
                .containsExactly(3, 4);
    }

    @Test
    public void recognizesChecksAroundOriginAndUsageIncludingFlagsAndLocalPredicates() {
        assertThat(unchecked("""
                int pos = text.contains("?") ? text.indexOf('?') : text.length();
                return text.substring(pos);
                """)).isFalse();
        assertThat(unchecked("""
                int pos = text.indexOf('?');
                boolean found = pos >= 0;
                return found ? text.substring(pos) : "";
                """)).isFalse();
        assertThat(unchecked("""
                if (hasMarker(text)) { return text.substring(text.indexOf('?')); }
                return "";
                """)).isFalse();
        assertThat(unchecked("""
                boolean valid = text.contains("?") && !text.substring(text.indexOf('?')).isEmpty();
                return text;
                """)).isFalse();
        assertThat(unchecked("return text.substring(text.indexOf('?'));")).isTrue();
    }

    @Test
    public void recognizesGroupCapturesAndStreamFiltersButKeepsIndependentSearches() {
        assertThat(unchecked("""
                String value = matcher.group();
                return value.substring(value.indexOf(':'));
                """)).isFalse();
        assertThat(unchecked("""
                String value = matcher.group();
                return text.substring(text.indexOf(':'));
                """)).isTrue();
        assertThat(unchecked("""
                lines.filter(line -> line.contains("=")).forEach(line -> use(line.substring(line.indexOf('='))));
                return "";
                """)).isFalse();
        assertThat(unchecked("""
                lines.map(line -> line.trim()).forEach(line -> use(line.substring(line.indexOf('='))));
                return "";
                """)).isTrue();
    }

    @Test
    public void infersMissingSentinelOnlyForSearchResultsThatCanStillEqualMinusOne() {
        MethodCallExpr search = StaticJavaParser.parseExpression("s.lastIndexOf('.')").asMethodCallExpr();
        FlowValue result = SearchIndex.resultOf(search);
        NameExpr sentinel = new NameExpr("INDEX_NOT_FOUND");
        assertThat(SearchIndex.isNotFoundConstant(sentinel, FlowValue.unknown(), result)).isTrue();
        assertThat(SearchIndex.isNotFoundConstant(sentinel, FlowValue.unknown(), result.withRange(0, 5))).isFalse();
        assertThat(SearchIndex.isNotFoundConstant(sentinel, FlowValue.unknown(), FlowValue.number(-1, 5))).isFalse();
        assertThat(SearchIndex.isNotFoundConstant(sentinel, FlowValue.number(2, 2), result)).isFalse();
    }

    public boolean unchecked(String body) {
        CompilationUnit unit = StaticJavaParser.parse("""
                class Example {
                    public boolean hasMarker(String text) { return text.contains("?"); }
                    public String parse(String text, String other) {
                        %s
                    }
                }
                """.formatted(body));
        MethodCallExpr use = unit.findFirst(MethodCallExpr.class, call -> "substring".equals(call.getNameAsString()))
                .orElseThrow();
        MethodCallExpr search = use.findFirst(MethodCallExpr.class, SearchIndex::appliesTo)
                .or(() -> unit.findFirst(MethodCallExpr.class, SearchIndex::appliesTo)).orElseThrow();
        return IndexBounds.violation(SearchIndex.resultOf(search), FlowValue.NO_LENGTH, use).isPresent();
    }
}
