package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class FluentCallResolutionPrecisionTest {
    private static final String CLIENT = """
            package ui;
            import core.Factory;
            import decoy.Gateway;
            class Client {
                public void run(Factory factory) { factory.next().open().send(); }
            }
            """;
    private static final String FACTORY = """
            package core;
            import %s.Gateway;
            public class Factory {
                public Factory next() { return this; }
                public Gateway open() { return new Gateway(); }
            }
            """;

    public static List<SourceFile> project(String imported) {
        return RuleTests.project(Map.of(
                "ui/Client.java", CLIENT,
                "core/Factory.java", FACTORY.formatted(imported),
                "decoy/Gateway.java", "package decoy; public class Gateway { public void send() {} }",
                "actual/Gateway.java", "package actual; public class Gateway { public void send() {} }"));
    }

    public static MethodDeclaration method(List<SourceFile> sources, String pkg, String name) {
        return sources.stream().map(SourceFile::unit)
                .filter(unit -> unit.getPackageDeclaration().orElseThrow().getNameAsString().equals(pkg))
                .flatMap(unit -> unit.findAll(MethodDeclaration.class).stream())
                .filter(method -> method.getNameAsString().equals(name)).findFirst().orElseThrow();
    }

    @Test
    public void resolvesTheReturnTypeUsingImportsAtTheDeclarationInEitherIndexOrder() {
        for (boolean first : List.of(true, false)) {
            List<SourceFile> sources = project("actual");
            MethodDeclaration remote = method(sources, "actual", "send");
            MethodDeclaration decoy = method(sources, "decoy", "send");
            MethodDeclaration client = method(sources, "ui", "run");
            if (first) {
                assertThat(CallGraph.incoming(sources).uniqueCallsTo(remote)).hasSize(1);
            }
            CallGraph graph = CallGraph.of(sources);
            assertThat(graph.callsTo(remote)).singleElement().satisfies(edge -> assertThat(edge.caller()).isSameAs(client));
            assertThat(graph.callsTo(decoy)).isEmpty();
            assertThat(graph.callsFrom(client)).hasSize(3);
            assertThat(CallGraph.incoming(sources).uniqueCallsTo(remote)).hasSize(1);
        }
    }

    @Test
    public void explicitLibraryImportDoesNotBindToAProjectNamesake() {
        List<SourceFile> sources = project("external");
        CallGraph graph = CallGraph.of(sources);
        assertThat(graph.callsTo(method(sources, "actual", "send"))).isEmpty();
        assertThat(graph.callsTo(method(sources, "decoy", "send"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "class Maker<T> { public T make() { return null; } }",
            "class Maker { public <T> T make() { return null; } }"
    })
    public void aTypeParameterIsNotAClassWithTheSameName(String maker) {
        List<SourceFile> sources = RuleTests.project(Map.of("Client.java", maker + """
                class T { public void consume() {} }
                class Client { public void run(Maker maker) { maker.make().consume(); } }
                """));
        MethodCallExpr call = sources.getFirst().unit().findFirst(MethodCallExpr.class,
                site -> site.getNameAsString().equals("consume")).orElseThrow();
        assertThat(CallGraph.of(sources).targetsOf(call)).isEmpty();
    }

    @Test
    public void resolvesOnlyUnambiguousFactoryOverloads() {
        List<SourceFile> sources = RuleTests.project(Map.of("Client.java", """
                class Alpha { public void consume() {} }
                class Beta { public void consume() {} }
                class Maker {
                    public Alpha make(String s) { return new Alpha(); }
                    public Beta make(byte[] bytes) { return new Beta(); }
                    public void run(String name, byte[] bytes) {
                        make(name).consume();
                        make(bytes).consume();
                        make(unknown()).consume();
                    }
                }
                """));
        List<MethodCallExpr> calls = sources.getFirst().unit().findAll(MethodCallExpr.class,
                call -> call.getNameAsString().equals("consume"));
        CallGraph graph = CallGraph.of(sources);
        assertThat(graph.targetsOf(calls.get(0))).containsExactly(sources.getFirst().unit().getClassByName("Alpha")
                .orElseThrow().getMethodsByName("consume").getFirst());
        assertThat(graph.targetsOf(calls.get(1))).containsExactly(sources.getFirst().unit().getClassByName("Beta")
                .orElseThrow().getMethodsByName("consume").getFirst());
        assertThat(graph.targetsOf(calls.get(2))).isEmpty();
    }
}
