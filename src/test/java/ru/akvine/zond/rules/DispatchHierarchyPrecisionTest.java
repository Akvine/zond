package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.performance.HttpCallInLoopRule;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.ProjectUsages;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class DispatchHierarchyPrecisionTest {
    private static final String PROGRAM = """
            package probes;
            import java.util.*;
            public class %s {
                public @interface %s {}
                @%s public interface Api%s { int %s(int key); }
                public static Api%s client;
                public interface Port { int apply(int key); }
                %s
                public static boolean run() {
                    int[] counter = new int[1];
                    client = key -> { counter[0]++; return key; };
                    load(%s, List.of(1,2,3));
                    return counter[0] > 1;
                }
                public static void load(Port port, List<Integer> ids) {
                    %s;
                }
            }
            """;

    public static void sample(Map<String, String> samples, boolean database, String shape, String call) {
        String annotation = database ? "Repository" : "FeignClient";
        String suffix = database ? "Repository" : "Client";
        String method = database ? "findById" : "lookup";
        String object = shape.contains("enum Worker") ? "Worker.ACTIVE" : "new Worker()";
        for (String action : List.of("value + 1", "client." + method + "(value)")) {
            String name = "Dispatch" + samples.size();
            samples.put("probes/" + name + ".java", PROGRAM.formatted(name, annotation, annotation, suffix,
                    method, suffix, shape.replace("ACTION", "public int apply(int value) { return " + action + "; }"),
                    object, call));
        }
    }

    @Test
    public void actualImplementationControlsRepeatedEffects(@TempDir Path temp) throws Exception {
        List<String> shapes = List.of(
                "public enum Worker implements Port { ACTIVE; ACTION }",
                "public record Worker() implements Port { ACTION }",
                "public static class Base { ACTION } public static class Worker extends Base implements Port {}",
                "public abstract static class Base implements Port {} public static class Worker extends Base { ACTION }",
                "public interface Left extends Port {} public interface Right extends Port {} "
                        + "public record Worker() implements Left, Right { ACTION }",
                "public interface Sub extends Port { default ACTION } public static class Worker implements Sub {}");
        for (boolean database : List.of(false, true)) {
            Map<String, String> samples = new LinkedHashMap<>();
            for (String shape : shapes) {
                for (String call : List.of("ids.stream().map(port::apply).toList()",
                        "ids.stream().map(value -> port.apply(value)).toList()", "for (int value : ids) { port.apply(value); }")) {
                    sample(samples, database, shape, call);
                }
            }
            Rule rule = database ? new RepositoryCallInLoopRule() : new HttpCallInLoopRule();
            List<String> mismatches = new ArrayList<>();
            try (URLClassLoader compiled = RuntimeSamples.compile(temp.resolve(database ? "db" : "http"), samples)) {
                for (Map.Entry<String, String> sample : samples.entrySet()) {
                    String type = sample.getKey().replace(".java", "").replace('/', '.');
                    boolean repeated = (boolean) compiled.loadClass(type).getMethod("run").invoke(null);
                    if (RuleTests.check(rule, sample.getValue()).size() != (repeated ? 1 : 0)) {
                        mismatches.add(type + " repeated=" + repeated);
                    }
                }
            }
            assertThat(mismatches).as(rule.code()).isEmpty();
        }
    }

    public static void assertOwner(List<SourceFile> sources, String expected) {
        CallGraph graph = CallGraph.of(sources);
        MethodCallExpr call = sources.stream().flatMap(source -> source.nodesOf(MethodCallExpr.class).stream())
                .filter(site -> site.getNameAsString().equals("apply")).findFirst().orElseThrow();
        MethodReferenceExpr reference = sources.stream()
                .flatMap(source -> source.nodesOf(MethodReferenceExpr.class).stream()).findFirst().orElseThrow();
        List<MethodDeclaration> targets = graph.targetsOf(call);
        assertThat(targets).hasSize(1);
        assertThat(targets.getFirst().findAncestor(ClassOrInterfaceDeclaration.class)
                .flatMap(ClassOrInterfaceDeclaration::getFullyQualifiedName)).contains(expected);
        assertThat(MethodReferences.targets(reference, graph.classes())).singleElement().isSameAs(targets.getFirst());
    }

    @Test
    public void sameNamesInSiblingTypesAreIndependent() {
        String container = """
                public static class %s {
                    public interface Port { int apply(int key); }
                    public static class Worker implements Port { public int apply(int key) { return key; } }
                }
                """;
        List<SourceFile> sources = RuleTests.project(Map.of("app/Operations.java", """
                package app;
                public class Operations {
                    %s
                    %s
                    public void load(Second.Port port, java.util.List<Integer> keys) {
                        port.apply(1);
                        keys.stream().map(port::apply).toList();
                    }
                }
                """.formatted(container.formatted("First"), container.formatted("Second"))));
        assertOwner(sources, "app.Operations.Second.Worker");
    }

    @Test
    public void inheritedContractIsLimitedToStaticReceiverAndItsSubtypes() {
        List<SourceFile> sources = RuleTests.project(Map.of("app/Operations.java", """
                package app;
                public interface Root { int apply(int key); }
                public interface Child extends Root {}
                public class First implements Root { public int apply(int key) { return key; } }
                public class Second implements Child { public int apply(int key) { return key; } }
                public class Operations {
                    public void load(Child port, java.util.List<Integer> keys) {
                        port.apply(1);
                        keys.stream().map(port::apply).toList();
                    }
                }
                """));
        assertOwner(sources, "app.Second");
    }

    @Test
    public void structurallyEqualClassesKeepTheirOwnFilesAndSubclasses() {
        String types = """
                package %s;
                public class Container {
                    public static class Port { public int apply(int value) { return value; } }
                    public static class Worker extends Port {}
                }
                """;
        List<SourceFile> sources = RuleTests.project(Map.of(
                "left/Container.java", types.formatted("left"), "right/Container.java", types.formatted("right"),
                "app/Operations.java", """
                        package app;
                        import right.Container;
                        public class Operations {
                            public void load(Container.Port port, java.util.List<Integer> keys) {
                                port.apply(1);
                                keys.stream().map(port::apply).toList();
                            }
                        }
                        """));
        ProjectClasses classes = ProjectClasses.of(sources);
        for (SourceFile source : sources) {
            for (ClassOrInterfaceDeclaration type : source.nodesOf(ClassOrInterfaceDeclaration.class)) {
                assertThat(classes.fileOf(type)).isSameAs(source);
                if (type.getNameAsString().equals("Port")) {
                    assertThat(classes.subclasses(type)).singleElement().satisfies(child ->
                            assertThat(classes.fileOf(child)).isSameAs(source));
                }
            }
        }
        assertOwner(sources, "right.Container.Port");
    }

    @Test
    public void aCycleInIncompleteSourcesCannotReenterTheReceiver() {
        List<SourceFile> sources = RuleTests.project(Map.of("Broken.java", """
                public interface A extends B { int apply(int key); }
                public interface B extends A {}
                public class C implements B { public int apply(int key) { return key; } }
                """));
        ProjectClasses classes = ProjectClasses.of(sources);
        ClassOrInterfaceDeclaration root = classes.find("A").orElseThrow();
        assertThat(ProjectDeclarations.of(root).ancestors(root)).hasSize(1);
        assertThat(classes.hierarchy().implementations(root, root.getMethods().getFirst())).hasSize(1);
    }

    @Test
    public void useOfTheParentDoesNotActivateAnUnrelatedContractAddedByTheChild() {
        String program = """
                package app;
                public interface Original { void execute(); }
                public interface Additional { void execute(); }
                public class Base implements Original { public void execute() {} }
                public class Child extends Base implements Additional {}
                public class Application {
                    public static void main(String[] args) {
                        Original original = new Base();
                        Child child = new Child();
                        %s
                    }
                }
                """;
        for (String use : List.of("original.execute();", "child.execute();",
                "Runnable action = child::execute; action.run();", "Additional other = child; other.execute();")) {
            List<SourceFile> sources = RuleTests.project(Map.of("app/Application.java", program.formatted(use)));
            ProjectUsages uses = ProjectUsages.of(sources);
            MethodDeclaration additional = ProjectClasses.of(sources).find("Additional").orElseThrow().getMethods().getFirst();
            assertThat(uses.isMethodDead(additional)).as(use).isEqualTo(use.equals("original.execute();"));
        }
    }
}
