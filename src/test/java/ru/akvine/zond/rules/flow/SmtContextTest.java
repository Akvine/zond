package ru.akvine.zond.rules.flow;

import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import ru.akvine.zond.models.AnalysisRun;
import ru.akvine.zond.models.MethodStore;
import ru.akvine.zond.models.SourceFile;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.INDEX_OUT_OF_BOUNDS;
import static ru.akvine.zond.rules.flow.SmtBackend.Verdict;

public class SmtContextTest {
    private static final SmtOptions OPTIONS = new SmtOptions(true, 2000, 30, true, true, true);

    @ParameterizedTest
    @CsvSource({"0,NEVER", "1,ALWAYS"})
    public void guardsConstrainTheIndexByLengthAlone(int index, Verdict expected) {
        MethodDeclaration method = StaticJavaParser.parseMethodDeclaration("""
                char read(String value) {
                    if (value.isEmpty()) { return '?'; }
                    if (value.length()>1) { throw new IllegalArgumentException(); }
                    return value.charAt(%d);
                }
                """.formatted(index));
        try (Z3Backend backend = new Z3Backend(OPTIONS)) {
            TheoryProbe probe = backend.probe();
            assertThat(probe.violation(method, operation(method), false)).isEqualTo(expected);
            assertThat(probe.lengthOnly()).isTrue();
            assertThat(probe.incomplete()).isFalse();
        }
    }

    @ParameterizedTest
    @CsvSource({"s.startsWith(t) && s.contains(t),true", "s.equals(t),true", "t.equals(s),true",
            "s.startsWith(t) || s.contains(t),false", "!s.startsWith(t),false"})
    public void indexOfIsZeroOnlyForMandatoryPrefixes(String guard, boolean expected) {
        MethodDeclaration method = StaticJavaParser.parseMethodDeclaration("""
                int read(String s, String t) {
                    if (%s) { return 1 / s.indexOf(t); }
                    return 0;
                }
                """.formatted(guard));
        BinaryExpr divide = method.findFirst(BinaryExpr.class,
                expression -> expression.getOperator() == BinaryExpr.Operator.DIVIDE).orElseThrow();
        try (Z3Backend backend = new Z3Backend(OPTIONS)) {
            Verdict verdict = backend.probe().violation(method, divide, false);
            assertThat(verdict == Verdict.ALWAYS).isEqualTo(expected);
        }
    }

    @Test
    public void incompatibleStringConstraintsNeverJustifyAnIndexError() {
        MethodDeclaration method = StaticJavaParser.parseMethodDeclaration("""
                char read(String value) {
                    if (!value.equals("a")) { return '?'; }
                    if (value.length() == 1) { return '!'; }
                    return value.charAt(10);
                }
                """);
        try (Z3Backend backend = new Z3Backend(OPTIONS)) {
            TheoryProbe probe = backend.probe();
            assertThat(probe.violation(method, operation(method), false)).isEqualTo(Verdict.UNKNOWN);
            assertThat(probe.lengthOnly()).isFalse();
            assertThat(probe.incomplete()).isFalse();
        }
    }

    public MethodCallExpr operation(MethodDeclaration method) {
        return method.findFirst(MethodCallExpr.class, call -> call.getNameAsString().equals("charAt")).orElseThrow();
    }

    @Test
    public void recordFieldsAndShadowedParametersAreDistinct() {
        assertThat(scan("""
                record Header(int[] data) {
                    int safe(int i) {return i>=0 && i<data.length ? data[i] : 0;}
                    int bad(int i,int j) {if(i+j==data.length){return this.data[i+j];}return 0;}
                    int shadow(int i,int j,int[] data){if(i+j==data.length){return this.data[i+j];}return 0;}
                }
                """)).containsExactly(3);
    }

    @Test
    public void localAndAnonymousClassesCaptureArraysIncludingVarargs() {
        assertThat(scan("""
                class Header {
                    Object reader(int... data) {
                        class Local {
                            int safe(int i) {return i>=0 && i<data.length ? data[i] : 0;}
                            int bad(int a, int b) {if(a+b==data.length){return data[a+b];}return 0;}
                        }
                        return new Object(){
                            int safe(){int n=data.length; if(n>0){return data[n-1];}return 0;}
                            int bad(int a, int b) {if(a+b==data.length){return data[a+b];}return 0;}
                        };
                    }
                }
                """)).containsExactlyInAnyOrder(5,9);
    }

    public List<Integer> scan(String code) {
        StaticJavaParser.getParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21);
        CompilationUnit unit = StaticJavaParser.parse(code);
        List<SourceFile> files = List.of(new SourceFile(Path.of("Header.java"), unit));
        AnalysisRun run = new AnalysisRun(files, new MethodStore(Path.of("."), null, 64), 64);
        List<Integer> findings = FlowAnalysis.of(files, OPTIONS).findings(Set.of(INDEX_OUT_OF_BOUNDS)).stream()
                .map(location -> location.finding().node().getBegin().orElseThrow().line).toList();
        assertThat(run.summary()).noneMatch(line -> line.contains("Область значений SMT")
                || line.contains("Ошибка интерпретации метода") || line.contains("SMT не завершил"));
        return findings;
    }

    public static final class Outcomes implements SmtBackend {
        public final List<Query> probes = new ArrayList<>();
        public final List<Query> undecided = new ArrayList<>();

        @Override
        public Proof classify(Query query) {
            probes.add(query);
            return new SmtExamples(query).classify().orElseGet(() -> {
                undecided.add(query);
                return Proof.UNKNOWN;
            });
        }

        @Override
        public void close() {
        }
    }

    @Test
    public void relatedRemaindersHaveTwoConcreteOutcomes() {
        MethodDeclaration method = StaticJavaParser.parseMethodDeclaration("""
                int suffix(long count) {
                    long digits=count%10, lastTwo=count%100;
                    if(digits==1 && lastTwo!=11){return 1;}
                    if(digits>=2 && digits<=4 && (lastTwo<12||lastTwo>14)){return 2;}
                    return 0;
                }
                """);
        Outcomes outcomes = new Outcomes();
        try (SmtSession session = new SmtSession(OPTIONS, () -> outcomes)) {
            new FlowInterpreter(call -> java.util.Optional.empty(), true, session).run(method, Map.of());
        }
        assertThat(outcomes.probes).isNotEmpty();
        assertThat(outcomes.undecided).isEmpty();
    }
}
