package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.UnusedClassRule;
import ru.akvine.zond.rules.codesmell.UnusedCodeRule;
import ru.akvine.zond.rules.codesmell.UnusedLocalVariableRule;

public class DeadCodeAuditPrecisionTest {
    private final Rule members = new UnusedCodeRule();
    private final Rule locals = new UnusedLocalVariableRule();

    @Test
    public void aParameterPassedToTheSuperclassDoesNotReadTheField() {
        String source = """
                class Missing extends RuntimeException {
                    private String message;
                    public Missing(String message) { super(message); }
                }
                """;
        assertThat(RuleTests.lines(members, source)).containsExactly(2);
        String read = source.replace("super(message);", "super(message); this.message = message; log(this.message);");
        assertThat(RuleTests.lines(members, read)).isEmpty();
    }

    @Test
    public void constructorWritesAloneDoNotConsumeAField() {
        String source = """
                class Provider {
                    private final Object permits;
                    public Provider() { this.permits = null; }
                    public Provider(Object permits) { this.permits = permits; }
                }
                class InMemory {
                    private final Object permits;
                    public InMemory(Object permits) { this.permits = permits; }
                    public Object acquire() { return permits; }
                }
                """;
        assertThat(RuleTests.check(members, source)).singleElement().satisfies(finding -> {
            assertThat(finding.line()).isEqualTo(2);
            assertThat(finding.message()).contains("'permits'", "побочные эффекты");
            assertThat(finding.confidence()).isEqualTo(Confidence.PROBABLE);
        });
    }

    @Test
    public void simpleStoreDiffersFromReadingAReceiverAnArrayOrTheOldValue() {
        String source = """
                class State {
                    private int discarded;
                    private int sum;
                    private int counter;
                    private int[] data;
                    private State nested;
                    public void update() {
                        (discarded) = load();
                        sum += 1;
                        counter++;
                        data[0] = 4;
                        nested.sum = 3;
                    }
                }
                """;
        assertThat(RuleTests.lines(members, source)).containsExactly(2);
        assertThat(RuleTests.lines(members, source.replace("load()", "discarded + 1"))).isEmpty();
    }

    @Test
    public void respectImplicitReadersAndScheduledWork() {
        String source = """
                class Job {
                    private int progress;
                    private volatile int signal;
                    private int inspected;
                    public void update() { progress = 1; signal = 1; inspected = 1; }
                    @Scheduled(fixedDelay = 1000) public void publish() { log(progress); }
                    public void inspect() throws Exception { Job.class.getDeclaredField("inspected"); }
                }
                class Snapshot implements java.io.Serializable {
                    private int status;
                    public Snapshot(int value) { status = value; }
                }
                @Entity class Row {
                    private int id;
                    public Row(int value) { id = value; }
                }
                """;
        assertThat(RuleTests.lines(members, source)).isEmpty();
    }

    @Test
    public void throwingPathsDoNotConsumeTheInitializersOfTableAndLimit() {
        String source = """
                class Codes {
                    public int select(int[][] rows, boolean first) {
                        int limit = 0;
                        for (int i = 0; i < rows.length; i++) {
                            int[] table = {0};
                            try { table = rows[i]; }
                            catch (RuntimeException failure) { throw failure; }
                            if (first) { limit = table[0]; }
                            else { limit = table[1]; }
                            if (limit > 0) { return limit; }
                        }
                        return -1;
                    }
                }
                """;
        assertThat(RuleTests.lines(locals, source)).containsExactly(3, 5);
        assertThat(RuleTests.lines(locals, source.replace("throw failure;", "return table[0] + limit;"))).isEmpty();
    }

    @Test
    public void twoSwitchesOverwriteBothDefaultsOnlyWhenEveryContinuingArmWrites() {
        String source = """
                class Capacity {
                    public int length(int[][] values, int mode, int level) {
                        int e = 0;
                        int m = 0;
                        switch (level) {
                            case 0: e = 0; break;
                            case 1: e = 1; break;
                            default: throw new IllegalArgumentException();
                        }
                        switch (mode) {
                            case 0: m = 0; break;
                            case 1: m = 1; break;
                            default: throw new IllegalArgumentException();
                        }
                        return values[e][m];
                    }
                }
                """;
        assertThat(RuleTests.lines(locals, source)).containsExactly(3, 4);
        assertThat(RuleTests.lines(locals, source.replace("default: throw new IllegalArgumentException();",
                "default: break;"))).isEmpty();
    }

    @Test
    public void aFallbackMustReachAReadToBeLive() {
        String source = """
                class Service {
                    public Object process(boolean fetch) {
                        Object order = null;
                        if (fetch) { order = load(); consume(order); }
                        boolean deleted = false;
                        try { deleted = delete(); consume(deleted); }
                        catch (RuntimeException failure) { retry(); }
                        Object digest = null;
                        try { digest = create(); }
                        catch (RuntimeException failure) { throw failure; }
                        return digest;
                    }
                }
                """;
        assertThat(RuleTests.lines(locals, source)).containsExactly(3, 5, 8);
        String withReads = source.replace("boolean deleted", "consume(order); boolean deleted")
                .replace("retry();", "consume(deleted);").replace("throw failure;", "retry();");
        assertThat(RuleTests.lines(locals, withReads)).isEmpty();
    }

    @Test
    public void distinguishDuplicateDtoNamesAndAConstantWithTheSameSpelling() {
        String main = """
                package app;
                import online.*;
                import old.TipsRequest;
                public class App {
                    private static final String DEBIT = "same";
                    public static void main(String[] args) {
                        System.out.println(new Request());
                        System.out.println(new Result());
                        System.out.println(new TipsRequest());
                        System.out.println(Keys.Live.CARD + DEBIT);
                    }
                }
                """;
        Map<String, String> sources = Map.of(
                "app/App.java", main,
                "app/Keys.java", """
                        package app;
                        public interface Keys {
                            interface Attributes { String DEBIT = "same"; }
                            interface Live { String CARD = "card"; }
                        }
                        """,
                "old/Request.java", "package old; public class Request {}",
                "old/Result.java", "package old; public class Result {}",
                "old/TipsRequest.java", "package old; public class TipsRequest {}",
                "online/Request.java", "package online; public class Request {}",
                "online/Result.java", "package online; public class Result {}");
        List<Violation> unused = RuleTests.checkProject(new UnusedClassRule(), sources);
        assertThat(unused).extracting(Violation::file)
                .containsExactlyInAnyOrder(Path.of("app/Keys.java"), Path.of("old/Request.java"), Path.of("old/Result.java"));
        assertThat(unused).anyMatch(item -> item.message().contains("Интерфейс 'Attributes'"));
        Map<String, String> used = new java.util.HashMap<>(sources);
        used.put("app/App.java", main.replace("Keys.Live.CARD + DEBIT",
                "Keys.Live.CARD + Keys.Attributes.DEBIT + new old.Request() + new old.Result()"));
        assertThat(RuleTests.checkProject(new UnusedClassRule(), used)).isEmpty();
    }
}
