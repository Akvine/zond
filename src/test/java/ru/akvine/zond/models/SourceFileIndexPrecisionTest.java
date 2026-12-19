package ru.akvine.zond.models;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithSimpleName;
import com.github.javaparser.ast.stmt.ThrowStmt;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class SourceFileIndexPrecisionTest {
    @Test
    public void preservesPreorderWhenConcreteNodeHasSubclasses() {
        CompilationUnit unit = StaticJavaParser.parse("class Sample { void run() { before(); after(); } }");
        CustomCall nested = new CustomCall("nested");
        unit.findFirst(MethodCallExpr.class).orElseThrow().addArgument(nested);
        SourceFile file = new SourceFile(Path.of("Sample.java"), unit);
        List<MethodCallExpr> expected = unit.findAll(MethodCallExpr.class);
        assertThat(expected).hasSize(3);

        List<List<MethodCallExpr>> results = IntStream.range(0, 40).parallel()
                .mapToObj(index -> file.nodesOf(MethodCallExpr.class))
                .toList();
        for (List<MethodCallExpr> calls : results) {
            assertThat(calls).isSameAs(results.get(0));
            for (int position = 0; position < expected.size(); position++) {
                assertThat(calls.get(position)).isSameAs(expected.get(position));
            }
        }
        assertThat(file.nodesOf(CustomCall.class)).containsExactly(nested);
        assertThatThrownBy(() -> results.get(0).clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    public void neverRescansClassGroupsOnExactOrMissingQueries() {
        MethodCallExpr call = new MethodCallExpr("run");
        NameExpr name = new NameExpr("value");
        CountingGroups groups = new CountingGroups();
        groups.put(MethodCallExpr.class, List.of(call));
        groups.put(NameExpr.class, List.of(name));
        List<Node> ordered = List.of(call, name);
        SourceFile.NodeIndex index = new SourceFile.NodeIndex(ordered, groups);
        int initialReads = groups.keyReads;

        for (int repetition = 0; repetition < 100; repetition++) {
            assertThat(index.lookup(MethodCallExpr.class)).isSameAs(groups.get(MethodCallExpr.class));
            assertThat(index.lookup(ThrowStmt.class)).isEmpty();
            assertThat(index.lookup(Node.class)).isSameAs(ordered);
        }
        assertThat(groups.keyReads).isEqualTo(initialReads);
        assertThat(index.lookup(Expression.class)).containsExactly(call, name);
        assertThat(index.lookup(Expression.class)).isSameAs(index.lookup(Expression.class));
        assertThat(index.lookup(NodeWithSimpleName.class)).containsExactly(call, name);
    }

    public static final class CustomCall extends MethodCallExpr {
        public CustomCall(String name) {
            super(name);
        }
    }

    public static final class CountingGroups extends HashMap<Class<?>, List<Node>> {
        private int keyReads;

        @Override
        public Set<Class<?>> keySet() {
            keyReads++;
            return super.keySet();
        }
    }
}
