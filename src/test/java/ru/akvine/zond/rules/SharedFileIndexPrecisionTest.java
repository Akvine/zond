package ru.akvine.zond.rules;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.SourceIndexes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.StringLiterals;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class SharedFileIndexPrecisionTest {
    public SourceFile file(String source) {
        return new SourceFile(Path.of("Input.java"), StaticJavaParser.parse(source));
    }

    @Test
    public void preservesSourceOrderAndSharesOnlyFullyKnownExpressionsInTheSameTree() {
        SourceFile first = file("""
                class Input {
                    public String build(String dynamic) {
                        String a = "a" + ("b" + "c");
                        String b = "skip" + dynamic;
                        return "d";
                    }
                }
                """);
        SourceFile second = file("class Input { String a = \"e\"; }");
        List<StringLiterals.LiteralText> known = StringLiterals.findComplete(first);
        assertThat(known).extracting(StringLiterals.LiteralText::text).containsExactly("abc", "d");
        assertThat(known).isSameAs(StringLiterals.findComplete(first)).isEqualTo(StringLiterals.findComplete(first.unit()));
        assertThat(StringLiterals.findComplete(second)).extracting(StringLiterals.LiteralText::text).containsExactly("e");
        assertThatThrownBy(known::clear).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    public void foldsDeepConcatenationsWithoutRecursiveCallsOrGrowingPrefixes() {
        Expression value = new StringLiteralExpr("start");
        for (int i = 0; i < 12_000; i++) {
            value = new BinaryExpr(value, new StringLiteralExpr("x"), BinaryExpr.Operator.PLUS);
        }
        assertThat(StringLiterals.textOf(value)).contains("start" + "x".repeat(12_000));
    }

    @Test
    public void concurrentReadersPublishOneValuePerTreeAndFailedBuildsCanRetry() throws Exception {
        SourceFile source = file("class Input {}");
        SourceIndexes.Key<Object> key = new SourceIndexes.Key<>();
        assertThatThrownBy(() -> source.indexed(key, input -> {
            throw new IllegalStateException("interrupted");
        })).isInstanceOf(IllegalStateException.class);
        AtomicInteger builds = new AtomicInteger();
        List<Future<Object>> futures = new ArrayList<>();
        try (ExecutorService executor = Executors.newFixedThreadPool(4)) {
            for (int i = 0; i < 32; i++) {
                futures.add(executor.submit(() -> source.indexed(key, input -> {
                    builds.incrementAndGet();
                    return new Object();
                })));
            }
            Object value = futures.getFirst().get();
            for (Future<Object> future : futures) {
                assertThat(future.get()).isSameAs(value);
            }
            assertThat(file("class Input {}").indexed(key, input -> new Object())).isNotSameAs(value);
        }
        assertThat(builds.get()).isOne();
    }

    @Test
    public void aDeclarationInAnotherUnitDoesNotShadowAnExplicitJavaImport() {
        CompilationUnit library = file("""
                package sample;
                import java.util.Objects;
                class Input { public boolean same() { return Objects.equals(1,2); } }
                """).unit();
        CompilationUnit local = file("""
                package other;
                class Objects { public boolean same() { return Objects.equals(1,2); } }
                """).unit();
        ProjectDeclarations declarations = ProjectDeclarations.of(List.of(library, local));
        library.setData(ProjectDeclarations.KEY, declarations);
        local.setData(ProjectDeclarations.KEY, declarations);

        assertThat(MethodCalls.isStaticCallOn(library.findFirst(MethodCallExpr.class).orElseThrow(), "java.util.Objects"))
                .isTrue();
        assertThat(MethodCalls.isStaticCallOn(local.findFirst(MethodCallExpr.class).orElseThrow(), "java.util.Objects"))
                .isFalse();
    }
}
