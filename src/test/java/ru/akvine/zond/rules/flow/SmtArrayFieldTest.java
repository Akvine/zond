package ru.akvine.zond.rules.flow;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.AnalysisRun;
import ru.akvine.zond.models.MethodStore;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.flow.SmtFormula.Input;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.INDEX_OUT_OF_BOUNDS;
import static ru.akvine.zond.rules.flow.SmtFormula.Kind.LENGTH;

public class SmtArrayFieldTest {
    private static final SmtOptions OPTIONS = new SmtOptions(true, 2000, 30, true, true, true);

    @Test
    public void resolvesArrayInputsByOwnerAndLexicalScope() {
        CompilationUnit unit = StaticJavaParser.parse("""
                class Packet {
                    final byte[] data = new byte[3];
                    byte[] mutable;
                    volatile byte[] latest;
                    int size(byte[] data, Packet other, int... flags) {
                        return this.data.length + data.length + flags.length + other.data.length
                                + mutable.length + latest.length;
                    }
                    int own() { return data.length; }
                    class Nested { int outer() { return Packet.this.data.length + data.length; } }
                }
                """);
        SmtFormula reader = new SmtFormula();
        List<SmtFormula.Term> terms = unit.findAll(FieldAccessExpr.class,
                        expression -> expression.getNameAsString().equals("length")).stream()
                .map(expression -> reader.read(expression, Map.of()))
                .toList();
        Input field = new Input("this.data", LENGTH);
        assertThat(terms).containsExactly(
                field, new Input("data", LENGTH), new Input("flags", LENGTH), null, null, null, field, null, null);
    }

    @Test
    public void tracksOnlyTheKnownOuterDimensionOfFinalArrayFields() {
        CompilationUnit unit = StaticJavaParser.parse("""
                class Packet {
                    static final byte PREFIX[] = {1, 2, 3};
                    @NonNull final int[] codes = new int[] {4, 5};
                    final int[][] grid = new int[4][20];
                    final int[] empty = {};
                    final int[] changingSize = new int[size()];
                    int[] mutable = new int[1];
                    int size() { return 2; }
                }
                """);
        FlowState state = new FlowState();
        FlowFields fields = FlowAnalysis.of(List.of()).initialFields(unit.getType(0));
        fields.initialize(state, false, new HashMap<>(), new HashMap<>());
        assertThat(new Input("this.PREFIX", LENGTH).domain(state)).isEqualTo(IntegralRange.constant(3, false));
        assertThat(state.get("this.codes").length()).isEqualTo(2);
        assertThat(state.get("this.grid").length()).isEqualTo(4);
        assertThat(state.get("this.empty").length()).isZero();
        assertThat(state.get("this.changingSize").length()).isEqualTo(FlowValue.NO_LENGTH);
        assertThat(state.get("this.mutable").length()).isEqualTo(FlowValue.NO_LENGTH);
    }

    @Test
    public void provesOutOfBoundsWithoutEquatingDifferentArrays() {
        List<Integer> lines = indexFindings("""
                class Packet {
                    final int[] data;
                    Packet(int[] data) { this.data = data; }
                    int bad(int x, int y) { if (x+y == data.length) return data[x+y]; return 0; }
                    int explicit(int x, int y) { if (x+y == this.data.length) return data[x+y]; return 0; }
                    int shadow(int x, int y, int[] data) { if (x+y == data.length) return this.data[x+y]; return 0; }
                    int other(int x, int y, Packet p) { if (x+y == p.data.length) return data[x+y]; return 0; }
                    int safe(int x, int y) { if (x+y >= 0 && x+y < data.length) return data[x+y]; return 0; }
                }
                """);
        assertThat(lines).containsExactly(4, 5);
    }

    @Test
    public void nestedArrayLoopsAndBinaryHeadersHaveUsableDomains() {
        List<Integer> lines = indexFindings("""
                class Packet {
                    static final byte PREFIX[] = {1, 2, 3};
                    final int[][] parts;
                    Packet(int[][] parts) { this.parts = parts; }
                    int total() {
                        int sum = 0;
                        for (int k = 0; k < parts.length; k++) {
                            int[] tab = parts[k];
                            for (int i = 0; i < tab.length; i++) { sum += tab[i]; }
                        }
                        return sum;
                    }
                    int count(int read, int suffix) {
                        if (read == PREFIX.length && suffix >= 0) { return read + (suffix << 8); }
                        return 0;
                    }
                    byte[] encode(byte[] bytes) {
                        byte[] result = new byte[PREFIX.length + 4 + bytes.length];
                        result[PREFIX.length + 1] = (byte) (bytes.length >>> 8);
                        return result;
                    }
                    int pastEnd() { return PREFIX[PREFIX.length]; }
                }
                """);
        assertThat(lines).containsExactly(22);
    }

    private List<Integer> indexFindings(String source) {
        SourceFile file = new SourceFile(Path.of("Packet.java"), StaticJavaParser.parse(source));
        List<SourceFile> files = List.of(file);
        AnalysisRun run = new AnalysisRun(files, new MethodStore(Path.of("."), null, 64), 64);
        List<Integer> lines = FlowAnalysis.of(files, OPTIONS).findings(Set.of(INDEX_OUT_OF_BOUNDS)).stream()
                .map(location -> location.finding().node().getBegin().orElseThrow().line)
                .toList();
        assertThat(run.summary()).noneMatch(line ->
                line.contains("Область значений SMT") || line.contains("Ошибка интерпретации метода"));
        return lines;
    }
}
