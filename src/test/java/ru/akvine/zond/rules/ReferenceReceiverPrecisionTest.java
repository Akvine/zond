package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.UnusedMethodRule;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.ProjectUsages;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class ReferenceReceiverPrecisionTest {
    public static void example(Map<String, String> programs, String kind, String source, boolean numeric) {
        String type = "Action" + programs.size();
        String literal = kind.equals("enum") ? type + ".ONLY" : "new " + type + "()";
        String start = switch (kind) {
            case "enum" -> "enum " + type + " { ONLY;";
            case "record" -> "record " + type + "() {";
            default -> "class " + type + " {";
        };
        String method = "apply" + type;
        String modifier = source.equals("static") ? "static " : "";
        String argument = numeric ? "Integer" : "Object";
        String invocation = source.equals("unbound")
                ? "BiConsumer<" + type + "," + argument + "> job = calls." + type + "::" + method + "; job.accept(obj, 1);"
                : "Consumer<" + argument + "> job = " + source.replace("static", type).replace("NEW", literal)
                        + "::" + method + "; job.accept(1);";
        String runner = source.equals("this") ? invocation : "";
        String main = source.equals("this") ? "obj.run();" : invocation;
        programs.put("calls/" + type + ".java", """
                package calls;
                import java.util.function.*;
                public %s
                    public static int selected;
                    public %svoid %s(Number value) { selected = 1; }
                    public %svoid %s(Object value) { selected = 2; }
                    public static class Holder { public %s callback = %s; }
                    public static %s create() { return %s; }
                    public void run() { %s }
                    public static void main(String[] args) {
                        %s obj = %s;
                        Holder box = new Holder();
                        %s
                    }
                }
                """.formatted(start, modifier, method, modifier, method, type, literal, type, literal, runner, type,
                literal, main));
    }

    @Test
    public void verifiesBothOverloadsForClassesEnumsAndRecords(@TempDir Path temp) throws Exception {
        Map<String, String> programs = new LinkedHashMap<>();
        for (String kind : List.of("class", "record", "enum")) {
            for (String scope : List.of("NEW", "this", "obj", "static", "unbound", "box.callback", "create()")) {
                example(programs, kind, scope, true);
                example(programs, kind, scope, false);
            }
        }
        Map<String, String> expected = new HashMap<>();
        try (URLClassLoader compiled = RuntimeSamples.compile(temp, programs)) {
            for (String path : programs.keySet()) {
                Class<?> sample = compiled.loadClass(path.replace('/', '.').replace(".java", ""));
                sample.getMethod("main", String[].class).invoke(null, (Object) new String[0]);
                int result = sample.getField("selected").getInt(null);
                assertThat(result).isIn(1, 2);
                expected.put(sample.getSimpleName(), result == 1 ? "Number" : "Object");
            }
        }
        compare(RuleTests.project(programs), expected);
        compare(new FileSystemSourceLoader().load(temp).sources(), expected);
    }

    public static void compare(List<SourceFile> sources, Map<String, String> expected) {
        ProjectClasses classes = ProjectClasses.of(sources);
        ProjectUsages usages = ProjectUsages.of(sources);
        List<String> differences = new ArrayList<>();
        assertThat(sources).hasSize(expected.size());
        for (SourceFile source : sources) {
            String name = source.path().getFileName().toString().replace(".java", "");
            MethodReferenceExpr reference = source.nodesOf(MethodReferenceExpr.class).getFirst();
            List<MethodDeclaration> targets = MethodReferences.targets(reference, classes);
            for (MethodDeclaration candidate : source.nodesOf(MethodDeclaration.class)) {
                if (!candidate.getNameAsString().equals(reference.getIdentifier())) {
                    continue;
                }
                boolean called = candidate.getParameter(0).getTypeAsString().equals(expected.get(name));
                boolean reached = targets.size() == 1 && targets.getFirst() == candidate;
                if (called != reached || called == usages.isMethodDead(candidate)) {
                    differences.add(name + " " + reference + " " + candidate.getSignature() + " expected=" + called);
                }
            }
        }
        assertThat(differences).isEmpty();
    }

    @Test
    public void resolvesImportedTypesAndDoesNotUseUnrelatedMethodsForJdkReferences() {
        Map<String, String> sources = Map.of(
                "api/Mapper.java", "package api; public record Mapper() { public int length() { return 1; } }",
                "app/Mapper.java", "package app; public class Mapper { public int length() { return 2; } }",
                "app/Runner.java", """
                        package app;
                        import api.Mapper;
                        import java.util.function.*;
                        class Runner {
                            public int trim() { return 1; }
                            public static void main(String[] args) {
                                new app.Mapper();
                                ToIntFunction<Mapper> fn = Mapper::length;
                                fn.applyAsInt(new Mapper());
                                UnaryOperator<String> clean = String::trim;
                                clean.apply("x");
                            }
                        }
                        """);
        assertThat(RuleTests.checkProject(new UnusedMethodRule(), sources))
                .extracting(Violation::file)
                .containsExactlyInAnyOrder(Path.of("app/Mapper.java"), Path.of("app/Runner.java"));
    }

    @Test
    public void inheritedBoundAndUnboundReferencesUseTheActualArrayType() {
        List<SourceFile> files = RuleTests.project(Map.of("Dispatch.java", """
                import java.util.function.*;
                interface Receiver<T> { default void handle(T value) {} }
                interface Channel<A> extends Receiver<A[]> {}
                class Dispatch implements Channel<String> {
                    public void handle(Object[] input) {}
                    public static void main(String[] args) {
                        Consumer<String[]> task = new Dispatch()::handle;
                        BiConsumer<Dispatch,String[]> next = Dispatch::handle;
                        next.accept(new Dispatch(), args);
                        task.accept(args);
                    }
                }
                """, "Marker.java", "@interface Marker {}"));
        assertThat(new UnusedMethodRule().checkProject(files)).extracting(Violation::line).containsExactly(5);
    }
}
