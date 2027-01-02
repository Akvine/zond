package ru.akvine.zond.rules.flow;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import ru.akvine.zond.models.SourceFile;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.flow.SmtBackend.Verdict;

public class ReferenceIdentityTest {
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "a[0]=0; b[0]=1; | UNKNOWN",
            "if(a==b){return 3;} a[0]=0; b[0]=1; | ALWAYS",
            "if(a!=b){return 3;} a[0]=0; b[0]=1; | NEVER",
            "if(a!=b){return 3;} int[] saved=b; b=newArray; saved[0]=0; | ALWAYS",
            "a[0]=0; int[] copy=a; copy[0]=3; | NEVER",
            "a[0]=0; int[] copy=new int[3]; copy[0]=3; | ALWAYS",
            "if(a==null){return 3;} if(a!=b){return 4;} b[0]=0; | ALWAYS",
            "if(a!=null){return 3;} a[0]=0; | UNKNOWN",
            "if(a==b){return 4;} if(b==newArray){return 3;} b[0]=1; a[0]=0; | ALWAYS"
    })
    public void verifiesBothOutcomesAcrossSymbolicArrayIdentities(String instructions, Verdict verdict) {
        MethodDeclaration method = StaticJavaParser.parseMethodDeclaration("""
                int divide(int[] a, int[] b, int[] newArray){
                    %s
                    return 10/a[0];
                }
                """.formatted(instructions));
        BinaryExpr goal = method.findFirst(BinaryExpr.class,
                expression -> expression.getOperator() == BinaryExpr.Operator.DIVIDE).orElseThrow();
        try (Z3Backend backend = new Z3Backend(new SmtOptions(true, 2000, 20, true, true, true))) {
            TheoryProbe probe = backend.probe();
            assertThat(probe.violation(method, goal, false)).isEqualTo(verdict);
            assertThat(probe.queried()).isTrue();
            assertThat(probe.incomplete()).isFalse();
        }
    }

    @Test
    public void impossibleEqualityIsRemovedWithoutRestrictingReassignments() {
        String code = """
                class Use {
                    static class Node { Node next; }
                    int impossible(Node a, Node b) {
                        if (a == b) { return 1; }
                        Node c = b;
                        if (c == a) { return 1 / 0; }
                        return 2;
                    }
                    int replacement(Node a, Node b) {
                        if (a == b) { return 1; }
                        b = a;
                        if (a == b) { return 1 / 0; }
                        return 2;
                    }
                    int field(Node a, Node b, Node holder) {
                        if (a == b) { return 1; }
                        holder.next = b;
                        if (a == holder.next) { return 1 / 0; }
                        holder.next = a;
                        if (a == holder.next) { return 1 / 0; }
                        return 2;
                    }
                }
                """;
        List<SourceFile> files = List.of(new SourceFile(Path.of("Use.java"), StaticJavaParser.parse(code)));
        assertThat(FlowAnalysis.of(files).findings(Set.of(FlowAnalysis.Kind.DIVISION_BY_ZERO)))
                .extracting(location -> location.finding().node().getBegin().orElseThrow().line)
                .containsExactlyInAnyOrder(12,20);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "a[0]=0; b[0]=1; | 0",
            "b[0]=1; a[0]=0; | 1",
            "a[0]=0; b[1]=1; | 1",
            "a[0]=0; b[0]=0; | 1",
            "if(a==b){return 3;} a[0]=0; b[0]=1; | 1",
            "if(a!=b){return 3;} a[0]=0; b[0]=1; | 0",
            "int[] x=b; a[0]=0; x[0]=1; | 0",
            "a[0]=0; b=new int[2]; b[0]=1; | 1",
            "a[0]=0; java.util.Arrays.fill(b,1); | 0",
            "if(a==b){return 1;} a[0]=0; java.util.Arrays.fill(b,1); | 1"
    })
    public void uncertainSharingCannotCreateADefiniteDivisionByZero(String instructions, int expected) {
        String code = """
                class Use {
                    public int divide(int[] a, int[] b) {
                        %s
                        return 10 / a[0];
                    }
                }
                """.formatted(instructions);
        List<SourceFile> files = List.of(new SourceFile(Path.of("Use.java"), StaticJavaParser.parse(code)));
        assertThat(FlowAnalysis.of(files).findings(Set.of(FlowAnalysis.Kind.DIVISION_BY_ZERO))).hasSize(expected);
    }

    @Test
    public void heapConstraintsSurviveProjectionAndOnlyCommonFactsSurviveJoins() {
        HeapState heap = new HeapState();
        heap.allocate("a", null, 0, null);
        heap.allocate("b", null, 1, null);
        HeapState other = new HeapState();
        other.adopt(heap);
        heap.assumeDistinct("a", "b");
        HeapState.Slice slice = heap.capture(Map.of("first", "a", "second", "b"), null, Map.of());
        assertThat(slice.distinct()).hasSize(1);
        HeapState target = new HeapState();
        target.allocate("first", null, 0, null);
        target.allocate("second", null, 1, null);
        target.seed(slice);
        assertThat(target.assumeSame("second", "first")).isFalse();
        HeapState joined = new HeapState();
        joined.join(heap, other);
        assertThat(joined.assumeSame("a", "b")).isTrue();
        other.assumeDistinct("b", "a");
        HeapState confirmed = new HeapState();
        confirmed.join(heap, other);
        assertThat(confirmed.assumeSame("a", "b")).isFalse();
    }
}
