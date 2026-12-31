package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.UnusedMethodRule;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ProjectUsages;
import ru.akvine.zond.rules.support.Types;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class OverriddenOverloadPrecisionTest {
    public record Overload(String bound, String inherited, String local, String first, String second) {
        public void addTo(Map<String, String> samples, boolean contract, boolean intermediate) {
            for (String argument : List.of(first, second)) {
                String type = "Handler" + samples.size();
                String parent = "Base" + type;
                String mid = "Sub" + type;
                String kind = contract ? "interface" : "class";
                String bridge = intermediate ? kind + " " + mid + "<U> extends " + parent + "<U> {}" : "";
                samples.put("contracts/" + type + ".java", """
                        package contracts;
                        %s %s<T> {
                            public %s void handle(%s input) { %s.called = 1; }
                        }
                        %s
                        public class %s %s %s<%s> {
                            public static int called;
                            public void handle(%s input) { called = 2; }
                            public static void main(String[] args) {
                                %s receiver = new %s();
                                receiver.handle(%s);
                            }
                        }
                        """.formatted(kind, parent, contract ? "default" : "", inherited, type, bridge, type,
                        contract ? "implements" : "extends", intermediate ? mid : parent, bound, local, type, type, argument));
            }
        }
    }

    @Test
    public void dispatchAndReachabilityAgreeWithCompiledJava(@TempDir Path temp) throws Exception {
        List<Overload> overloads = List.of(
                new Overload("String[]", "T", "Object[]", "new String[0]", "new Object[0]"),
                new Overload("String[]", "T", "Object...", "new String[0]", "new Object[0]"),
                new Overload("Integer[][]", "T", "Number[][]", "new Integer[1][0]", "new Number[0][]"),
                new Overload("Integer", "T[]", "Number[]", "new Integer[0]", "new Number[0]"),
                new Overload("String", "T...", "CharSequence...", "\"a\", \"b\"", "new StringBuilder()"),
                new Overload("Number[]", "T", "Object[]", "new Integer[1]", "new Object[1]"),
                new Overload("int[]", "T", "Number[]", "new int[0]", "new Number[0]"),
                new Overload("String", "T", "CharSequence", "\"a\"", "(CharSequence) \"a\""),
                new Overload("Integer", "T", "int", "(Integer) 2", "2"),
                new Overload("Long", "T", "Number", "(Long) 2L", "(Number) 2"),
                new Overload("String[]", "long id, T", "long id, Object[]", "1L, new String[0]", "1L, new Object[0]"));
        Map<String, String> samples = new LinkedHashMap<>();
        for (Overload overload : overloads) {
            for (boolean contract : List.of(true, false)) {
                overload.addTo(samples, contract, false);
                overload.addTo(samples, contract, true);
            }
        }
        Map<String, Integer> observed = new HashMap<>();
        try (URLClassLoader compiled = RuntimeSamples.compile(temp, samples)) {
            for (String file : samples.keySet()) {
                Class<?> sample = compiled.loadClass(file.replace('/', '.').replace(".java", ""));
                sample.getMethod("main", String[].class).invoke(null, (Object) new String[0]);
                observed.put(sample.getSimpleName(), sample.getField("called").getInt(null));
            }
        }
        assertDispatch(RuleTests.project(samples), observed, false);
        assertDispatch(new FileSystemSourceLoader().load(temp).sources(), observed, true);
    }

    public static void assertDispatch(List<SourceFile> sources, Map<String, Integer> observed, boolean solver) {
        assertThat(sources).hasSize(observed.size());
        CallGraph graph = CallGraph.of(sources);
        ProjectUsages usages = ProjectUsages.of(sources);
        List<String> differences = new ArrayList<>();
        for (SourceFile source : sources) {
            String type = source.path().getFileName().toString().replace(".java", "");
            int invoked = observed.get(type);
            assertThat(invoked).as(type).isIn(1, 2);
            MethodCallExpr call = source.nodesOf(MethodCallExpr.class).getFirst();
            for (MethodDeclaration declaration : source.nodesOf(MethodDeclaration.class)) {
                if (!declaration.getNameAsString().equals("handle")) {
                    continue;
                }
                TypeDeclaration<?> owner = (TypeDeclaration<?>) declaration.getParentNode().orElseThrow();
                boolean expected = invoked == (type.equals(owner.getNameAsString()) ? 2 : 1);
                boolean linked = graph.declarationOf(call).orElse(null) == declaration;
                boolean reached = !usages.isMethodDead(declaration);
                boolean resolved = solver && Types.declaration(call).orElse(null) == declaration;
                if (linked != expected || reached != expected || solver && resolved != expected) {
                    differences.add(owner.getNameAsString() + " " + declaration.getSignature() + " expected=" + expected
                            + " linked=" + linked + " reached=" + reached + " resolved=" + resolved);
                }
            }
        }
        assertThat(differences).as("solver=%s", solver).isEmpty();
    }

    @Test
    public void arrayDimensionsArePreservedAcrossSeveralBindings() {
        List<SourceFile> files = RuleTests.project(Map.of("App.java", """
                class Base<T> { public void accept(T payload) {} }
                class Middle<E> extends Base<E[]> {}
                class App extends Middle<Long[]> {
                    public void accept(Number[][] payload) {}
                    public static void main(String[] args) { new App().accept(new Long[0][1]); }
                }
                """, "Marker.java", "@interface Marker {}"));
        assertThat(new UnusedMethodRule().checkProject(files)).extracting(Violation::line).containsExactly(4);
    }

    @Test
    public void privateAndStaticMethodsDoNotImplementContractsAndUnknownParentsAreConservative() {
        List<SourceFile> files = RuleTests.project(Map.of("App.java", """
                class Base {
                    private void start(int value) {}
                    public static void prepare(int value) {}
                    public void copy(String... value) {}
                }
                class App extends Base {
                    public void start(int value) {}
                    public static void prepare(int value) {}
                    public void copy(String[] value) {}
                    @Scheduled public void schedule() {}
                    public static void main(String[] args) { new External(); }
                }
                class External implements vendor.Callback {
                    public void callback() {}
                }
                """, "Marker.java", "@interface Marker {}"));
        assertThat(new UnusedMethodRule().checkProject(files)).extracting(Violation::line)
                .contains(7, 8).doesNotContain(9, 10, 14);
    }

    @Test
    public void unresolvedStandaloneTypeDoesNotRequireAnEnclosingMethod() {
        com.github.javaparser.ast.type.ClassOrInterfaceType variable =
                com.github.javaparser.StaticJavaParser.parseClassOrInterfaceType("T");
        TypeDeclaration<?> receiver = RuleTests.parse(java.nio.file.Path.of("Box.java"),
                "class Box<T> {}").unit().getType(0);
        assertThat(ru.akvine.zond.rules.support.MethodSignatures.binding(variable, receiver)).isEmpty();
    }
}
