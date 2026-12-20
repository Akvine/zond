package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.AnalysisRun;
import ru.akvine.zond.models.MethodStore;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.concurrency.WorkerThreadLocalLeakRule;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class WorkerThreadLocalSearchTest {
    private final WorkerThreadLocalLeakRule rule = new WorkerThreadLocalLeakRule();

    private AnalysisRun inspect(String code, int expectedLeaks) {
        ScanContext context = EnterpriseSamples.sample(code);
        AnalysisRun run = new AnalysisRun(context.sources(), new MethodStore(Path.of("."), null, 64), 64, false);
        assertThat(rule.checkContext(context)).hasSize(expectedLeaks);
        return run;
    }

    @Test
    public void unrelatedDeepCallsDoNotExhaustSearchEvenWithOtherWriters() {
        String program = """
                class Job {
                    @Async public void execute() { a(); }
                    void a() { b(); }
                    void b() { c(); }
                    void c() { d(); }
                    void d() { e(); }
                    void e() { java.util.List<String> values = null; values.set(0, "x"); }
                    void synchronous(ThreadLocal<String> context) { %s }
                }
                """;
        assertThat(inspect(program.formatted(""), 0).partial()).isFalse();
        assertThat(inspect(program.formatted("context.set(\"x\");"), 0).partial()).isFalse();
    }

    @Test
    public void unrelatedBranchesCannotCrowdOutRealWriteOrCleanup() {
        String program = """
                class Job {
                    private ThreadLocal<String> tenant;
                    @Async public void execute() {
                        %s
                        setTenant(tenant);
                        %s
                    }
                    void unrelated() {}
                    void setTenant(ThreadLocal<String> context) { context.set("tenant"); }
                    void clear(ThreadLocal<String> context) { context.remove(); }
                }
                """;
        String unrelated = "unrelated();\n".repeat(80);
        assertThat(inspect(program.formatted(unrelated, ""), 1).partial()).isFalse();
        assertThat(inspect(program.formatted(unrelated, "clear(tenant);"), 0).partial()).isFalse();
    }

    @Test
    public void realDepthLimitStillAppearsInCoverage() {
        AnalysisRun run = inspect("""
                class Job {
                    ThreadLocal<String> tenant;
                    @Async public void execute() { a(); }
                    void a() { b(); }
                    void b() { c(); }
                    void c() { d(); }
                    void d() { e(); }
                    void e() { tenant.set("tenant"); }
                }
                """, 0);
        assertThat(run.coverage().summary()).anyMatch(line -> line.contains("Поиск ThreadLocal в вызываемых методах"));
    }

    @Test
    public void directWritesInLambdasOutsideMethodsAreStillChecked() {
        String code = """
                class Job {
                    ThreadLocal<String> local;
                    Job() {
                        CompletableFuture.runAsync(() -> { local.set("tenant"); });
                        CompletableFuture.runAsync(() -> local.set("other"));
                    }
                }
                """;
        assertThat(inspect(code, 2).partial()).isFalse();
    }

    @Test
    public void deferredLambdaIsNotExecutedByTheSurroundingWorker() {
        AnalysisRun run = inspect("""
                class Job {
                    ThreadLocal<String> tenant;
                    @Async public void execute() {
                        Runnable deferred = () -> tenant.set("tenant");
                    }
                }
                """, 0);
        assertThat(run.partial()).isFalse();
    }
}
