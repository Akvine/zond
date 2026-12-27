package ru.akvine.zond.rules;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.loaders.TypeImports;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.logical.MixedMockitoMatchersRule;
import ru.akvine.zond.rules.support.LibrarySymbols;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

public class StaticLibraryScopePrecisionTest {
    private static final String MOCKITO = "org.mockito.Mockito";

    @Test
    public void unrelatedTypesAndNestedSiblingsCannotShadowImports() {
        String example = """
                import static org.mockito.Mockito.*;
                class Suite {
                    public void exercise() { verify(client).request(anyString(), 1); }
                    public static class Stub {
                        public void exercise() { verify(client).request(anyString(), 1); }
                        public Client verify(Client value) { return value; }
                    }
                }
                class Unrelated { public Client verify(Client value) { return value; } }
                """;
        assertThat(RuleTests.check(new MixedMockitoMatchersRule(), example)).hasSize(1);
        assertThat(resolve(example)).containsExactly(true, false);
    }

    @Test
    public void explicitStaticOwnerWinsOverWildcardOnAnotherType() {
        String source = """
                import static org.mockito.Mockito.*;
                import static audit.Checks.verify;
                class Usage { public void run() { verify(client); } }
                """;
        assertThat(resolve(source)).containsExactly(false);
        assertThat(resolve(source.replace("import static audit.Checks.verify;", ""))).containsExactly(true);
        assertThat(resolve(source.replace("audit.Checks", "org.mockito.Mockito"))).containsExactly(true);
    }

    @Test
    public void resolvesInsideAnonymousAndEnclosingClasses() {
        assertThat(resolve("""
                import static org.mockito.Mockito.verify;
                class Consumer {
                    public void run() {
                        verify(client);
                        Runnable action = new Runnable() {
                            public void run() { verify(client); }
                            public void verify(Client value) { }
                        };
                    }
                }
                class Outer {
                    public void verify(Client value) { }
                    public class Inner { public void run() { verify(client); } }
                }
                """)).containsExactly(true, false, false);
    }

    @Test
    public void inheritedVisibleMethodsTakePrecedenceOverStaticImports() {
        String source = """
                package app;
                import static org.mockito.Mockito.verify;
                class Subject extends Base { public void check() { verify(client); } }
                """;
        for (String access : List.of("public", "protected", "private")) {
            List<SourceFile> files = RuleTests.project(Map.of("app/Subject.java", source, "app/Base.java",
                    "package app; class Base { " + access + " void verify(Client value) {} }"));
            files.forEach(file -> TypeImports.install(file.unit()));
            MethodCallExpr call = files.stream().flatMap(file -> file.nodesOf(MethodCallExpr.class).stream())
                    .findFirst().orElseThrow();
            assertThat(LibrarySymbols.on(call, MOCKITO)).as(access).isEqualTo(access.equals("private"));
        }
    }

    @Test
    public void indexIsSharedByReadersAndRemainsLocalToItsCompilationUnit() {
        String unit = "import static org.mockito.Mockito.verify; class Subject { public void run() { verify(client); } }";
        MethodCallExpr first = calls(unit).getFirst();
        MethodCallExpr second = calls(unit.replace("org.mockito.Mockito", "audit.Checks")).getFirst();
        assertThat(IntStream.range(0, 1000).parallel().allMatch(index ->
                LibrarySymbols.on(first, MOCKITO) && !LibrarySymbols.on(second, MOCKITO))).isTrue();
    }

    private List<Boolean> resolve(String source) {
        List<Boolean> result = new ArrayList<>();
        for (MethodCallExpr call : calls(source)) {
            result.add(LibrarySymbols.on(call, MOCKITO));
        }
        return result;
    }

    private List<MethodCallExpr> calls(String source) {
        CompilationUnit unit = RuleTests.parse(Path.of("Sample.java"), source).unit();
        TypeImports.install(unit);
        return unit.findAll(MethodCallExpr.class, call -> call.getNameAsString().equals("verify"));
    }
}
