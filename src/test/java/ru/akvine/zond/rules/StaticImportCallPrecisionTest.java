package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;

public class StaticImportCallPrecisionTest {
    private List<String> targets(String body) {
        List<SourceFile> files = RuleTests.project(Map.of(
                "app/App.java", "package app; " + body,
                "catalog/Helpers.java", """
                        package catalog;
                        public class Helpers {
                            public static void collect(int size) {}
                            public static void collect(String name) {}
                            public static void count() {}
                            private static void internal() {}
                            public void instance() {}
                        }
                        """,
                "other/Helpers.java", """
                        package other;
                        public class Helpers {
                            public static void collect(String name) {}
                            public static void count() {}
                        }
                        """));
        CallGraph graph = CallGraph.of(files);
        SourceFile app = files.stream().filter(file -> file.path().endsWith("App.java")).findFirst().orElseThrow();
        return app.nodesOf(MethodCallExpr.class).stream().flatMap(call -> graph.targetsOf(call).stream())
                .map(this::qualifiedSignature).toList();
    }

    private String qualifiedSignature(MethodDeclaration method) {
        return method.findCompilationUnit().orElseThrow().getPackageDeclaration().orElseThrow().getNameAsString()
                + "." + method.getSignature().asString();
    }

    @Test
    public void explicitStaticImportsAndOverloadsWorkWhenNoSymbolSolverIsAvailable() {
        assertThat(targets("""
                import static catalog.Helpers.collect;
                import static other.Helpers.*;
                class App { void run() { collect(1); collect("x"); count(); } }
                """)).containsExactly("catalog.collect(int)", "catalog.collect(String)", "other.count()");
    }

    @Test
    public void theClosestDeclarationWinsEvenInAnInnerClass() {
        assertThat(targets("""
                import static catalog.Helpers.count;
                class App {
                    void count() {}
                    class Worker { void run() { count(); } }
                }
                """)).containsExactly("app.count()");
    }

    @Test
    public void ambiguousOrNonStaticImportsAndQualifiedThisDoNotSupplyTargets() {
        assertThat(targets("""
                import static catalog.Helpers.*;
                import static other.Helpers.*;
                class App { void run() { this.count(); count(); instance(); internal(); collect("a"); } }
                """)).isEmpty();
    }

    @Test
    public void aMissingExplicitImportDoesNotBindToAnotherProjectWithTheSameType() {
        assertThat(targets("""
                import external.Helpers;
                import static external.Helpers.collect;
                class App { void run() { Helpers.count(); collect("x"); } }
                """)).isEmpty();
    }
}
