package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.concurrency.PeriodicTaskWithoutCatchRule;
import ru.akvine.zond.rules.logical.UsuallyCheckedResultIgnoredRule;
import ru.akvine.zond.rules.performance.HttpClientPerCallRule;
import ru.akvine.zond.rules.resources.ExecutorGracefulShutdownRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class LifecycleDispatchPrecisionTest {
    private static final String POOLS = """
            package sample;
            public class Pools {
                public static ScheduledExecutorService create(ThreadFactory factory) {
                    return new LoggingPool(factory);
                }
                private static Runnable protect(Runnable job) {
                    return () -> { try { job.run(); } catch (Exception ex) { log.error("failed", ex); } };
                }
                private static Callable<Object> protect(Callable<Object> job) { return job; }
                public static class LoggingPool extends ScheduledThreadPoolExecutor {
                    public LoggingPool(ThreadFactory factory) { super(1, factory); }
                    public ScheduledFuture<?> scheduleWithFixedDelay(Runnable job, long delay, long period, TimeUnit unit) {
                        return super.scheduleWithFixedDelay(protect(job), delay, period, unit);
                    }
                }
            }
            """;
    private static final String JOB = """
            package jobs;
            import static sample.Pools.create;
            public class Job {
                private final ScheduledExecutorService pool;
                public Job() { pool = create(new MyThreadFactory()); }
                public void start() {
                    pool.scheduleWithFixedDelay(this::load, 0, 1, MINUTES);
                    pool.scheduleAtFixedRate(this::load, 0, 1, MINUTES);
                }
                private void load() { store.update(); }
            }
            """;

    @Test
    public void schedulerFactoryProtectsOnlyTheOverriddenOperation() {
        assertThat(periodic(POOLS, JOB)).containsExactly(8);
        assertThat(periodic(POOLS, JOB.replace("import static sample.Pools.create;", "import sample.Pools;")
                .replace("pool = create(", "this.pool = Pools.create("))).containsExactly(8);
        assertThat(periodic(POOLS.replace("protect(job),", "job,"), JOB)).containsExactly(7, 8);
        assertThat(periodic(POOLS.replace("Exception ex", "IOException ex"), JOB)).containsExactly(7, 8);
        assertThat(periodic(POOLS.replace("ex); }", "ex); throw new RuntimeException(ex); }"), JOB)).containsExactly(7, 8);
        assertThat(periodic(POOLS, JOB.replace("sample.Pools.create", "library.Pools.create"))).containsExactly(7, 8);
        assertThat(periodic(POOLS, JOB.replace("final Scheduled", "Scheduled")
                .replace("void start() {", "void start() { pool = createPlain();"))).containsExactly(7, 8);
    }

    private List<Integer> periodic(String pools, String job) {
        return RuleTests.checkProject(new PeriodicTaskWithoutCatchRule(), Map.of("Pools.java", pools, "Job.java", job))
                .stream().map(Violation::line).toList();
    }

    @Test
    public void rethrownFailureStillStopsAPeriodicTask() {
        assertThat(RuleTests.lines(new PeriodicTaskWithoutCatchRule(), """
                class TimerOwner {
                    public void begin() {
                        pool.scheduleAtFixedRate(() -> { try { run(); } catch (Exception ex) { throw ex; } }, 1, 1, DAYS);
                        pool.scheduleAtFixedRate(() -> { try { run(); } catch (Exception ex) { log(ex); } }, 1, 1, DAYS);
                    }
                }
                """)).containsExactly(3);
    }

    @Test
    public void awaitingOnBehalfOfCallerDoesNotGiveTheAdapterShutdownOwnership() {
        String example = """
                abstract class Adapter extends AbstractExecutorService {
                    private final ExecutorService pool = Executors.newSingleThreadExecutor();
                    public boolean awaitTermination(long time, TimeUnit unit) throws InterruptedException {
                        return pool.awaitTermination(time, unit);
                    }
                }
                """;
        ExecutorGracefulShutdownRule rule = new ExecutorGracefulShutdownRule();
        assertThat(RuleTests.lines(rule, example)).isEmpty();
        assertThat(RuleTests.lines(rule, example.replace("extends AbstractExecutorService", ""))).containsExactly(4);
        assertThat(RuleTests.lines(rule, example.replace("return pool.", "pool.shutdown(); return pool."))).contains(4);
    }

    @Test
    public void callsThatRequirePresenceOrSaveAnEntityCanDiscardTheReturnedValue() {
        String sample = """
                class Service {
                    private Repository repository;
                    private DataManager dataManager;
                    public Entity requireExisting(long id) { return repository.findById(id).orElseThrow(); }
                    public View getView(long id) { return new View(requireExisting(id)); }
                    public Entity updateEntity(Entity record) { return dataManager.save(record); }
                    public void use(Entity row) {
                        show(getView(1)); show(getView(2)); show(getView(3)); show(getView(4)); getView(5);
                        show(updateEntity(row)); show(updateEntity(row)); show(updateEntity(row)); show(updateEntity(row)); updateEntity(row);
                    }
                }
                """;
        UsuallyCheckedResultIgnoredRule rule = new UsuallyCheckedResultIgnoredRule();
        assertThat(RuleTests.lines(rule, sample)).isEmpty();
        assertThat(RuleTests.lines(rule, sample.replace("orElseThrow()", "orElse(null)"))).containsExactly(8);
        assertThat(RuleTests.lines(rule, sample.replace("dataManager.save(record)", "repository.findRelated(record)")))
                .containsExactly(9);
    }

    @Test
    public void firePropertyChangeIsVoidOnlyForTheActualJavaBeansContract() {
        String sample = """
                import java.beans.PropertyChangeSupport;
                class Events {
                    private PropertyChangeSupport support;
                    public void notifyAllItems() {
                        Runnable a = () -> support.firePropertyChange("a", null, a1);
                        Runnable b = () -> support.firePropertyChange("b", null, b1);
                        Runnable c = () -> support.firePropertyChange("c", null, c1);
                        Runnable d = () -> support.firePropertyChange("d", null, d1);
                        support.firePropertyChange("e", null, e1);
                    }
                }
                """;
        UsuallyCheckedResultIgnoredRule rule = new UsuallyCheckedResultIgnoredRule();
        assertThat(RuleTests.lines(rule, sample)).isEmpty();
        assertThat(RuleTests.lines(rule, sample.replace("java.beans.", "app.").replace("Runnable", "Supplier<Boolean>")))
                .containsExactly(9);
    }

    @Test
    public void transportPoolingCannotBeInferredFromTheTemplateConstructor() {
        assertThat(RuleTests.check(new HttpClientPerCallRule(), """
                class Api {
                    public String fetch() {
                        RestTemplate client = new RestTemplate();
                        return client.getForObject("/items", String.class);
                    }
                }
                """)).singleElement().satisfies(issue -> assertThat(issue.message())
                .contains("транспорта").doesNotContain("проходит TLS"));
    }
}
