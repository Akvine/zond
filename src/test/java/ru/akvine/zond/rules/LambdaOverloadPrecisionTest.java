package ru.akvine.zond.rules;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class LambdaOverloadPrecisionTest {
    private static final String SOURCE = """
            import java.util.function.Supplier;
            public final class Tasks {
                public static <T> T run(String name, Supplier<T> action) {
                    return action.get();
                }
                public static void run(String name, Runnable action) {
                    run(name, () -> {
                        action.run();
                        return null;
                    });
                }
                public static String value() {
                    String result = Tasks.run("outer", () -> {
                        String nested = Tasks.run("inner", () -> "value");
                        return nested;
                    });
                    Tasks.run("empty", () -> {});
                    Tasks.run("setup", () -> {
                        Supplier<String> inner = () -> { return "do not count me"; };
                        inner.get();
                    });
                    return result;
                }
            }
            """;

    @Test
    public void respectsLambdaShapesWithoutATypeSolver() {
        checkTargets(RuleTests.project(Map.of("Tasks.java", SOURCE)));
    }

    @Test
    public void checksTheResolvedOverloadAgainstTheLambdaBody(@TempDir Path directory) throws IOException {
        Files.writeString(directory.resolve("Tasks.java"), SOURCE);
        checkTargets(new FileSystemSourceLoader().load(directory).sources());
    }

    private void checkTargets(List<SourceFile> sources) {
        CallGraph graph = CallGraph.of(sources);
        List<MethodCallExpr> calls = sources.getFirst().nodesOf(MethodCallExpr.class).stream()
                .filter(call -> call.getNameAsString().equals("run") && call.getArguments().size() == 2).toList();
        assertThat(calls).hasSize(5);
        assertThat(calls).extracting(call -> graph.declarationOf(call)
                        .map(method -> method.getParameter(1).getTypeAsString()).orElse("?"))
                .containsExactly("Supplier<T>", "Supplier<T>", "Supplier<T>", "Runnable", "Runnable");
    }

    @Test
    public void projectInterfacesHaveTheirOwnArityAndReturnContract() {
        List<SourceFile> sources = RuleTests.project(Map.of("Dispatch.java", """
                interface Runnable { int evaluate(int value); }
                interface Step { void accept(int value); }
                interface Factory { String create(); }
                class Dispatch {
                    public void apply(Runnable callback) { callback.evaluate(1); }
                    public void apply(Step callback) { callback.accept(1); }
                    public void apply(Factory callback) { callback.create(); }
                    public void run() {
                        apply(value -> value + 1);
                        apply(value -> { if (value == 1) { return; } System.out.println(value); });
                        apply(() -> "created");
                        apply(value -> { throw new IllegalStateException(); });
                        apply(value -> System.out.println(value));
                    }
                }
                """));
        CallGraph graph = CallGraph.of(sources);
        List<MethodCallExpr> calls = sources.getFirst().nodesOf(MethodCallExpr.class).stream()
                .filter(call -> call.getNameAsString().equals("apply")).toList();
        assertThat(calls).extracting(call -> graph.declarationOf(call)
                        .map(method -> method.getParameter(0).getTypeAsString()).orElse("?"))
                .containsExactly("Runnable", "Step", "Factory", "?", "?");
    }
}
