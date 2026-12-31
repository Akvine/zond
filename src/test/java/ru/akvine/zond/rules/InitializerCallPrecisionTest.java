package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.MethodDeclaration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ProjectUsages;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class InitializerCallPrecisionTest {
    private static final String PROGRAM = """
            package dispatch;
            public class Entry {
                public static int hits;
                public static int misses;
                public static int handle(int key) { hits++; return key; }
                public static int handle(String key) { misses++; return 0; }

                public static class Worker {
                    public Worker() { this(handle(1)); }
                    public Worker(int value) { handle(2); }
                    private final int state = handle(3);
                    private static final int start = handle(4);
                    static { handle(5); }
                    { handle(6); }
                    private final Runnable task = () -> handle(7);
                }

                public record Job(int id) {
                    public Job() { this(handle(8)); }
                    public Job { handle(9); }
                }

                public enum Mode {
                    ENABLED(handle(10));
                    private Mode(int value) {}
                }

                public static void main(String[] args) {
                    new Worker().task.run();
                    new Job();
                    Mode.valueOf("ENABLED");
                    handle(11);
                }
            }
            """;

    @Test
    public void resolvesEachSiteOnceBeforeAndAfterGraphCompletion(@TempDir Path temp) throws Exception {
        Map<String, String> programs = Map.of("dispatch/Entry.java", PROGRAM);
        try (URLClassLoader compiled = RuntimeSamples.compile(temp, programs)) {
            Class<?> type = compiled.loadClass("dispatch.Entry");
            type.getMethod("main", String[].class).invoke(null, (Object) new String[0]);
            assertThat(type.getField("hits").getInt(null)).isEqualTo(11);
            assertThat(type.getField("misses").getInt(null)).isZero();
        }
        check(RuleTests.project(programs));
        check(new FileSystemSourceLoader().load(temp).sources());
    }

    public static void check(List<SourceFile> sources) {
        List<MethodDeclaration> overloads = sources.getFirst().unit().getType(0).getMethodsByName("handle");
        MethodDeclaration selected = overloads.getFirst();
        MethodDeclaration unused = overloads.getLast();
        assertThat(CallGraph.incoming(sources).uniqueCallsTo(selected)).hasSize(1);
        assertThat(CallGraph.unambiguousIncoming(sources).uniqueCallsTo(selected)).isEmpty();
        CallGraph.Invocations entries = CallGraph.unambiguousInvocations(sources);
        List<CallGraph.Invocation> partial = entries.uniqueCallsTo(selected);
        assertThat(partial).hasSize(11).extracting(call -> call.site().getArgument(0).toString())
                .containsExactlyInAnyOrder("1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11");
        assertThat(partial).filteredOn(CallGraph.Initialization.class::isInstance).hasSize(10);
        assertThat(entries.uniqueCallsTo(unused)).isEmpty();
        CallGraph full = CallGraph.of(sources);
        assertThat(full.hasInitializerCall(selected)).isTrue();
        assertThat(full.hasInitializerCall(unused)).isFalse();
        assertThat(entries.uniqueCallsTo(selected)).containsExactlyElementsOf(partial);
        assertThat(partial).allSatisfy(call -> assertThat(full.targetsOf(call.site())).containsExactly(selected));
        ProjectUsages usages = ProjectUsages.of(sources);
        assertThat(usages.isMethodDead(selected)).isFalse();
        assertThat(usages.isMethodDead(unused)).isTrue();
    }

    @Test
    public void testInitializerDoesNotConstrainProductionCalls() {
        List<SourceFile> sources = RuleTests.project(Map.of(
                "src/main/java/dispatch/Port.java", """
                        package dispatch;
                        public class Port {
                            public static int open(int port) { return port; }
                            public static int run() { return open(12); }
                        }
                        """,
                "src/test/java/dispatch/PortTest.java", """
                        package dispatch;
                        public class PortTest {
                            private final int probe = Port.open(99);
                        }
                        """));
        MethodDeclaration method = sources.stream().flatMap(file -> file.nodesOf(MethodDeclaration.class).stream())
                .filter(item -> item.getNameAsString().equals("open")).findFirst().orElseThrow();
        CallGraph.of(sources);
        assertThat(CallGraph.unambiguousInvocations(sources).uniqueCallsTo(method)).singleElement()
                .satisfies(call -> assertThat(call.site().getArgument(0).toString()).isEqualTo("12"));
        assertThat(CallGraph.unambiguousIncoming(sources).uniqueCallsTo(method)).hasSize(1);
    }
}
