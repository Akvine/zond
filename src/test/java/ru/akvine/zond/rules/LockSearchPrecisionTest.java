package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.MethodDeclaration;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.AnalysisRun;
import ru.akvine.zond.models.MethodStore;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.concurrency.CrossMethodLockCycleRule;
import ru.akvine.zond.rules.support.CallGraph;

import static org.assertj.core.api.Assertions.assertThat;

public class LockSearchPrecisionTest {
    @Test
    public void reverseReachabilityUsesIdentityAndHandlesRecursion() {
        ScanContext context = EnterpriseSamples.sample("""
                class A {
                    void run() { first(); }
                    void first() { second(); }
                    void second() { first(); change(); }
                    void change() {}
                }
                class B {
                    void run() { first(); }
                    void first() { change(); }
                    void change() {}
                }
                """);
        CallGraph graph = CallGraph.of(context.sources());
        List<MethodDeclaration> methods = context.sources().getFirst().nodesOf(MethodDeclaration.class);
        Set<MethodDeclaration> reached = graph.callersReaching(List.of(methods.get(3), methods.get(3)));
        assertThat(reached).hasSize(4);
        for (int i = 0; i < methods.size(); i++) {
            assertThat(reached.contains(methods.get(i))).isEqualTo(i < 4);
        }
        assertThat(graph.callersReaching(List.of())).isEmpty();
    }

    @Test
    public void irrelevantCallsCannotExhaustTheBudgetBeforeTheRealInversion() {
        String code = """
                class Service {
                    final Object first = new Object(), second = new Object();
                    void work() { read(); }
                    int read() { return 1; }
                    void take(Object monitor) { synchronized (monitor) {} }
                    void one() { synchronized (first) { %s take(second); } }
                    void two() { synchronized (second) { take(first); } }
                }
                """.formatted("work();".repeat(120));
        assertThat(inspect(code, 1).partial()).isFalse();
        assertThat(inspect(code.replace("take(first)", "take(second)"), 0).partial()).isFalse();
    }

    @Test
    public void explicitLocksAcquiredInTwoHelpersCanConflictUntilReleased() {
        String code = """
                class Service {
                    final Lock first = new ReentrantLock(), second = new ReentrantLock();
                    void enterA() { first.lock(); }
                    void exitA() { first.unlock(); }
                    void enterB() { second.lock(); }
                    void one() { enterA(); enterB(); }
                    void two() { enterB(); enterA(); }
                }
                """;
        assertThat(inspect(code, 1).partial()).isFalse();
        assertThat(inspect(code.replace("enterA(); enterB();", "enterA(); exitA(); enterB();"), 0)
                .partial()).isFalse();
    }

    @Test
    public void reachableDeepLockRemainsVisibleAsAnAnalysisLimit() {
        AnalysisRun analysis = inspect("""
                class Service {
                    final Object other = new Object();
                    synchronized void enter() { first(); }
                    void first() { second(); }
                    void second() { third(); }
                    void third() { fourth(); }
                    void fourth() { fifth(); }
                    void fifth() { sixth(); }
                    void sixth() { take(); }
                    void take() { synchronized (other) {} }
                }
                """, 0);
        assertThat(analysis.coverage().summary()).anyMatch(line -> line.contains("Глубина поиска порядка блокировок"));
    }

    private AnalysisRun inspect(String source, int expected) {
        ScanContext context = EnterpriseSamples.sample(source);
        AnalysisRun run = new AnalysisRun(context.sources(), new MethodStore(Path.of("."), null, 64), 64, false);
        assertThat(new CrossMethodLockCycleRule().checkContext(context)).hasSize(expected);
        return run;
    }
}
