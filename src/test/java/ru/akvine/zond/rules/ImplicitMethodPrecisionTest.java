package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.MethodDeclaration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.UnusedMethodRule;
import ru.akvine.zond.rules.support.ProjectUsages;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class ImplicitMethodPrecisionTest {
    public record Contract(String type, String callback, String overload, String invoke) {
        public void addTo(Map<String, String> programs, boolean inherited) {
            String name = "Tested" + programs.size();
            String parent = "Bridge" + name;
            String intermediate = inherited ? "interface " + parent + " extends " + type + " {}" : "";
            programs.put("contracts/" + name + ".java", """
                    package contracts;
                    import java.util.*;
                    import java.util.function.*;
                    %s
                    public class %s implements %s {
                        public static int called;
                        public %s
                        public %s
                        public static void main(String[] args) throws Exception {
                            %s handler = new %s();
                            handler.%s;
                        }
                    }
                    """.formatted(intermediate, name, inherited ? parent : type, callback, overload, type, name, invoke));
        }
    }

    @Test
    public void protectsOnlyTheCallbackActuallyCalledThroughAJdkContract(@TempDir Path temp) throws Exception {
        List<Contract> callbacks = List.of(
                new Contract("Consumer<String>", "void accept(String value) { called++; }",
                        "void accept(Integer value) { called--; }", "accept(\"value\")"),
                new Contract("Consumer<String[]>", "void accept(String... values) { called++; }",
                        "void accept(Object[] values) { called--; }", "accept(args)"),
                new Contract("IntConsumer", "void accept(int value) { called++; }",
                        "void accept(Integer value) { called--; }", "accept(1)"),
                new Contract("UnaryOperator<String>", "String apply(String value) { called++; return value; }",
                        "String apply(Integer value) { called--; return null; }", "apply(\"x\")"),
                new Contract("Runnable", "void run() { called++; }", "void run(long delay) { called--; }", "run()"),
                new Contract("AutoCloseable", "void close() { called++; }",
                        "void close(String reason) { called--; }", "close()"),
                new Contract("Comparable<Integer>", "int compareTo(Integer n) { called++; return 0; }",
                        "int compareTo(Long n) { called--; return 1; }", "compareTo(0)"));
        Map<String, String> programs = new LinkedHashMap<>();
        for (Contract contract : callbacks) {
            contract.addTo(programs, true);
            contract.addTo(programs, false);
        }
        try (URLClassLoader compiled = RuntimeSamples.compile(temp, programs)) {
            for (String file : programs.keySet()) {
                Class<?> sample = compiled.loadClass(file.replace('/', '.').replace(".java", ""));
                sample.getMethod("main", String[].class).invoke(null, (Object) new String[0]);
                assertThat(sample.getField("called").getInt(null)).as(file).isEqualTo(1);
            }
        }
        compare(RuleTests.project(programs));
        compare(new FileSystemSourceLoader().load(temp).sources());
    }

    public static void compare(List<SourceFile> sources) {
        ProjectUsages usages = ProjectUsages.of(sources);
        List<String> differences = new ArrayList<>();
        for (SourceFile source : sources) {
            List<MethodDeclaration> methods = source.nodesOf(MethodDeclaration.class);
            if (usages.isMethodDead(methods.getFirst()) || !usages.isMethodDead(methods.get(1))) {
                differences.add(source.path().getFileName() + " " + methods.get(1).getSignature());
            }
        }
        assertThat(differences).isEmpty();
    }

    @Test
    public void distinguishesIndexedBeanAccessFromApplicationOperations(@TempDir Path temp) throws Exception {
        Map<String, String> programs = Map.of("app/Catalog.java", """
                package app;
                public class Catalog implements java.io.Serializable {
                    public static int calls;
                    public int getCount() { calls++; return 0; }
                    public boolean isValid() { calls++; return true; }
                    public String getItem(int index) { calls++; return "text"; }
                    public void setItem(int index, String value) { calls++; }
                    public Object getThing(String id, long revision) { return null; }
                    public boolean isValid(long id) { return false; }
                    public void setItem(long tenant, String id) {}
                    public String toString(int format) { return ""; }
                    public boolean equals(String text) { return false; }
                    public void writeObject(String message) {}
                    public void readResolve(long id) {}
                    public void clean() {}
                }
                """, "app/Main.java", """
                package app;
                import java.beans.*;
                public class Main {
                    public static void main(String[] args) throws Exception {
                        Catalog obj = new Catalog();
                        for (PropertyDescriptor property : Introspector.getBeanInfo(Catalog.class, Object.class)
                                .getPropertyDescriptors()) {
                            if (property instanceof IndexedPropertyDescriptor indexed) {
                                indexed.getIndexedReadMethod().invoke(obj, 0);
                                indexed.getIndexedWriteMethod().invoke(obj, 0, "value");
                            } else if (property.getReadMethod() != null) {
                                property.getReadMethod().invoke(obj);
                            }
                        }
                    }
                }
                """);
        try (URLClassLoader compiled = RuntimeSamples.compile(temp, programs)) {
            compiled.loadClass("app.Main").getMethod("main", String[].class).invoke(null, (Object) new String[0]);
            assertThat(compiled.loadClass("app.Catalog").getField("calls").getInt(null)).isEqualTo(4);
        }
        assertThat(RuleTests.checkProject(new UnusedMethodRule(), programs)).extracting(Violation::line)
                .containsExactlyInAnyOrder(8, 9, 10, 11, 12, 13, 14, 15);
    }

    @Test
    public void preservesRecordsScheduledJobsAndUnresolvedExternalContracts() {
        Map<String, String> files = Map.of("Job.java", """
                class Job implements java.io.Serializable {
                    @Scheduled public void refresh() {}
                    @EventListener public void update(String event) {}
                    public void refresh(long revision) {}
                    public static void main(String[] args) { new Entry("value"); new Callback(); }
                }
                record Entry(String region) {
                    public String region() { return region.strip(); }
                }
                class Callback implements thirdparty.Unknown {
                    public void onStart() {}
                }
                """, "Marker.java", "@interface Marker {}");
        assertThat(RuleTests.checkProject(new UnusedMethodRule(), files))
                .extracting(Violation::line).containsExactly(4);
    }
}
