package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.MethodDeclaration;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

public class IncomingCallGraphTest {
    private static final Map<String, String> PROJECT = Map.of("Work.java", """
            class Work {
                public void run(String name, int id) {
                    start();
                    lookup(name);
                    end();
                    lookup(id);
                    lookup(name);
                }
                public void lookup(int key) {}
                public void lookup(String key) {}
                public void start() {}
                public void end() {}
            }
            """);

    @Test
    public void completionReusesResolvedEdgesAndRestoresOriginalOrder() {
        List<SourceFile> sources = RuleTests.project(PROJECT);
        MethodDeclaration run = method(sources, "run");
        MethodDeclaration strings = sources.getFirst().unit().getClassByName("Work").orElseThrow()
                .getMethodsByName("lookup").getLast();
        CallGraph.Incoming incoming = CallGraph.incoming(sources);
        List<CallGraph.Call> selected = incoming.uniqueCallsTo(strings);
        assertThat(selected).extracting(call -> call.site().toString()).containsExactly("lookup(name)", "lookup(name)");
        assertThat(incoming.uniqueCallsTo(strings).getFirst()).isSameAs(selected.getFirst());
        assertThat(incoming.uniqueCallsTo(method(sources, "end"))).hasSize(1);

        CallGraph complete = CallGraph.of(sources);
        assertThat(complete.callsFrom(run)).extracting(call -> call.site().toString())
                .containsExactly("start()", "lookup(name)", "end()", "lookup(id)", "lookup(name)");
        assertThat(complete.callsFrom(run).get(1)).isSameAs(selected.getFirst());
        assertThat(complete.callsTo(strings).getLast()).isSameAs(selected.getLast());
        assertThat(complete.callsTo(method(sources, "lookup"))).extracting(call -> call.site().toString())
                .containsExactly("lookup(id)");
        assertThat(CallGraph.of(sources)).isSameAs(complete);
        assertThat(CallGraph.incoming(sources).uniqueCallsTo(strings).getFirst()).isSameAs(selected.getFirst());
    }

    @Test
    public void reverseSearchRejectsAmbiguousImplementationsWithoutChangingFullGraph() {
        List<SourceFile> sources = RuleTests.project(Map.of("Catalogs.java", """
                interface Catalog {
                    public void lookup(int id);
                }
                class First implements Catalog {
                    public void lookup(int id) {}
                }
                class Second implements Catalog {
                    public void lookup(int id) {}
                }
                class Work {
                    public void run(Catalog catalog, int id) {
                        catalog.lookup(id);
                    }
                }
                """));
        MethodDeclaration first = sources.getFirst().unit().getClassByName("First").orElseThrow()
                .getMethodsByName("lookup").getFirst();
        assertThat(CallGraph.incoming(sources).uniqueCallsTo(first)).isEmpty();
        CallGraph complete = CallGraph.of(sources);
        assertThat(complete.callsTo(first)).hasSize(1);
        assertThat(complete.callsFrom(method(sources, "run"))).hasSize(2);
        assertThat(CallGraph.incoming(sources).uniqueCallsTo(first)).isEmpty();
    }

    @Test
    public void concurrentReadersSeeTheSameEdgesExactlyOnce() throws Exception {
        List<SourceFile> sources = RuleTests.project(PROJECT);
        CallGraph.Incoming incoming = CallGraph.incoming(sources);
        MethodDeclaration target = method(sources, "lookup");
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<List<CallGraph.Call>> backwards = pool.submit(() -> incoming.uniqueCallsTo(target));
            Future<CallGraph> all = pool.submit(() -> CallGraph.of(sources));
            List<CallGraph.Call> selected = backwards.get(10, TimeUnit.SECONDS);
            CallGraph graph = all.get(10, TimeUnit.SECONDS);
            assertThat(selected).hasSize(1);
            assertThat(graph.callsTo(target).getFirst()).isSameAs(selected.getFirst());
            assertThat(graph.callsFrom(method(sources, "run"))).hasSize(5);
        }
    }

    private MethodDeclaration method(List<SourceFile> sources, String name) {
        return sources.getFirst().unit().getClassByName("Work").orElseThrow().getMethodsByName(name).getFirst();
    }
}
