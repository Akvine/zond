package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ProjectUsages;
import ru.akvine.zond.rules.support.SharedParameterOverloads;

import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class SharedGenericOverloadPrecisionTest {
    private static final String FACTORY = """
            package api;
            import model.Token;
            public interface %1$s {
                public static <T> String encode(T value, Class<?> type) { return "%1$s.Class"; }
                public static <T> String encode(T value, Token<?> type) { return "%1$s.Token"; }
            }
            """;

    @Test
    public void missingDependencyDoesNotMakeEveryFactoryAndOverloadLive(@TempDir Path temp) throws Exception {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("model/Token.java", "package model; public abstract class Token<T> {}");
        sources.put("api/Binary.java", FACTORY.formatted("Binary"));
        sources.put("api/Text.java", FACTORY.formatted("Text"));
        sources.put("app/Main.java", """
                package app;
                import optional.Envelope;
                import model.Token;
                import api.Binary;
                import api.Text;
                public class Main {
                    public static String run() {
                        Envelope<String> body = new Envelope<>();
                        Token<String> ref = new Token<>() {};
                        return Binary.encode(body, ref) + " " + Text.encode(body, String.class);
                    }
                    public static void main(String[] args) { run(); }
                }
                """);
        Map<String, String> compiled = new LinkedHashMap<>(sources);
        compiled.put("optional/Envelope.java", "package optional; public record Envelope<T>() {}");
        try (URLClassLoader loader = RuntimeSamples.compile(temp.resolve("runtime"), compiled)) {
            Object calls = loader.loadClass("app.Main").getMethod("run").invoke(null);
            assertThat(calls).isEqualTo("Binary.Token Text.Class");
        }
        checkGraph(RuleTests.project(sources));
        Path partial = temp.resolve("application/src/main/java");
        for (Map.Entry<String, String> file : sources.entrySet()) {
            Path target = partial.resolve(file.getKey());
            Files.createDirectories(target.getParent());
            Files.writeString(target, file.getValue());
        }
        checkGraph(new FileSystemSourceLoader().load(partial).sources());
    }

    public void checkGraph(List<SourceFile> files) {
        CallGraph graph = CallGraph.of(files);
        ProjectUsages uses = ProjectUsages.of(files);
        List<MethodCallExpr> calls = files.stream().flatMap(file -> file.nodesOf(MethodCallExpr.class).stream())
                .filter(call -> call.getNameAsString().equals("encode")).toList();
        assertThat(calls).hasSize(2);
        assertThat(calls.stream().map(graph::targetsOf).toList()).allSatisfy(methods -> assertThat(methods).hasSize(1));
        assertThat(calls.stream().map(call -> graph.targetsOf(call).getFirst()).map(this::id))
                .containsExactlyInAnyOrder("Binary.Token", "Text.Class");
        assertThat(files.stream().flatMap(file -> file.nodesOf(MethodDeclaration.class).stream())
                .filter(method -> method.getNameAsString().equals("encode"))
                .filter(uses::isMethodDead).map(this::id)).containsExactlyInAnyOrder("Binary.Class", "Text.Token");
    }

    public String id(MethodDeclaration method) {
        TypeDeclaration<?> owner = (TypeDeclaration<?>) method.getParentNode().orElseThrow();
        return owner.getNameAsString() + "." + method.getParameter(1).getType().asClassOrInterfaceType().getNameAsString();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Class<?> type = String.class; encode(value, type);",
            "encode(value, (java.lang.Class<?>) input);",
            "encode(value, String[].class);"
    })
    public void supportsDeclaredTokensWithoutAProjectWideTypeSolver(String call) {
        SourceFile file = RuleTests.parse(Path.of("Binary.java"), FACTORY.formatted("Binary").replace(
                "public interface Binary {", "public interface Binary { public static void use(Missing value, Object input) { "
                        + call + " }"));
        TypeDeclaration<?> owner = file.unit().getType(0);
        MethodCallExpr site = file.nodesOf(MethodCallExpr.class).getFirst();
        assertThat(SharedParameterOverloads.select(site, owner, owner.getMethodsByName("encode")).map(this::id))
                .contains("Binary.Class");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "public static <T> int encode(T x, model.Token<?> type) { return 1; }",
            "public static <T extends Number> int encode(T x, Class<?> type) { return 1; }",
            "public static <T> int encode(T x, Class<T> type) { return 1; }",
            "public static <T> int encode(T x, Class<? extends CharSequence> type) { return 1; }",
            "public static <T> int encode(T x, Class<?>... type) { return 1; }",
            "public static <T> int encode(T x, external.Token<?> type) { return 1; }",
            "public static <T> int encode(T x, vendor.Class<?> type) { return 1; }"
    })
    public void conflictingBoundsWildcardsAndNamesCannotBeGuessed(String declaration) {
        String code = """
                package api;
                public class Binary {
                    public static <T> int encode(T x, Object type) { return 0; }
                    %s
                    public static int use(Missing value) { return encode(value, String.class); }
                }
                """.formatted(declaration);
        SourceFile file = RuleTests.parse(Path.of("Binary.java"), code);
        TypeDeclaration<?> owner = file.unit().getType(0);
        assertThat(SharedParameterOverloads.select(file.nodesOf(MethodCallExpr.class).getFirst(), owner,
                owner.getMethodsByName("encode"))).isEmpty();
    }

    @Test
    public void commonExternalTypeNeedNotBeGeneric() {
        String code = """
                package api;
                import optional.Envelope;
                import model.Token;
                public class Binary {
                    public static int encode(Envelope x, Class<?> type) { return 0; }
                    public static int encode(Envelope x, Token<?> type) { return 1; }
                    public static int use(Envelope value, Token<String> key) { return encode(value, key); }
                }
                """;
        SourceFile file = RuleTests.parse(Path.of("Binary.java"), code);
        TypeDeclaration<?> owner = file.unit().getType(0);
        assertThat(SharedParameterOverloads.select(file.nodesOf(MethodCallExpr.class).getFirst(), owner,
                owner.getMethodsByName("encode")).map(this::id)).contains("Binary.Token");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "public static void use(Missing x, Class<?>... types) { encode(x, types); }",
            "public static void use(Missing x) { encode(x, null); }",
            "public static void use(Missing x, vendor.Token<String> other) { encode(x, other); }",
            "public static <Token> void use(Missing x, Token token) { encode(x, token); }",
            "public static void use(Missing x, Class<?> type) { Binary.<Missing>encode(x, type); }"
    })
    public void unrelatedOrAmbiguousArgumentsDoNotSelectAFactory(String method) {
        SourceFile file = RuleTests.parse(Path.of("Binary.java"), FACTORY.formatted("Binary")
                .replace("public interface Binary {", "public interface Binary { " + method));
        TypeDeclaration<?> owner = file.unit().getType(0);
        assertThat(SharedParameterOverloads.select(file.nodesOf(MethodCallExpr.class).getFirst(), owner,
                owner.getMethodsByName("encode"))).isEmpty();
    }
}
