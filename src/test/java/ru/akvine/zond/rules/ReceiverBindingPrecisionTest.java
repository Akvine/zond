package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.performance.HttpCallInLoopRule;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;

import static org.assertj.core.api.Assertions.assertThat;

public class ReceiverBindingPrecisionTest {
    private static final String SAMPLE = """
            import java.util.*;
            interface Catalog { String label(int id); }
            class Cached implements Catalog {
                public String label(int id) { return String.valueOf(id); }
            }
            class Persistent implements Catalog {
                ItemRepository repository;
                RestTemplate client;
                public String label(int id) {
                    repository.findById(id);
                    return client.getForObject("/items/" + id, String.class);
                }
            }
            class Job {
                private final Catalog cached = new Cached();
                public static Catalog choose(boolean local) { return local ? new Cached() : new Persistent(); }
                public String forward(int id, Catalog service) { return find(service, id); }
                public String find(Catalog catalog, int id) { return catalog.label(id); }
                public void run(List<Integer> ids, boolean external) {
                    Catalog original = %s;
                    Catalog selected = original;
                    %s
                }
            }
            """;

    public void verify(String source, boolean expensive) {
        for (Rule rule : new Rule[]{new RepositoryCallInLoopRule(), new HttpCallInLoopRule()}) {
            assertThat(RuleTests.lines(rule, source)).as(rule.code()).hasSize(expensive ? 1 : 0);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"for (int id : ids) { selected.label(id); }", "ids.stream().map(selected::label).toList();",
            "ids.forEach(id -> selected.label(id));", "for (int id : ids) { forward(id, selected); }"})
    public void runtimeReceiverSurvivesAliasesAndArgumentReordering(String execution) {
        verify(SAMPLE.formatted("new Cached()", execution), false);
        verify(SAMPLE.formatted("this.cached", execution), false);
        verify(SAMPLE.formatted("choose(true)", execution), false);
        verify(SAMPLE.formatted("choose(false)", execution), true);
        verify(SAMPLE.formatted("new Persistent()", execution), true);
        verify(SAMPLE.formatted("choose(external)", execution), true);
    }

    @Test
    public void reassignmentAndMultipleEntriesRemainPossible() {
        verify(SAMPLE.formatted("new Cached()", """
                if (external) { selected = new Persistent(); }
                for (int id : ids) { selected.label(id); }
                """), true);
        verify(SAMPLE.formatted("new Cached()", """
                for (int id : ids) {
                    forward(id, selected);
                    forward(id, new Persistent());
                }
                """), true);
    }

    @Test
    public void doesNotAssumeEveryVirtualFactoryReturnsItsBaseImplementation() {
        String source = SAMPLE.replace("public static Catalog choose", "public Catalog choose");
        verify(source.formatted("choose(true)", "ids.stream().map(selected::label).toList();"), true);
    }

    public static final String WORKER = """
            import java.util.*;
            import java.util.function.*;
            import java.util.concurrent.*;
            class Reader implements %1$s {
                ItemRepository repository;
                RestTemplate client;
                public %2$s {
                    repository.findById(42);
                    client.getForObject("/items/42", String.class);
                    %3$s
                }
            }
            class Local implements %1$s {
                public %2$s { %3$s }
            }
            class Job {
                private final %1$s saved = new %4$s();
                private static %1$s create() { return new %4$s(); }
                public void run(List<Integer> ids) throws Exception {
                    %1$s original = %5$s;
                    %1$s work = original;
                    %6$s
                }
            }
            """;

    public static java.util.stream.Stream<Arguments> functionalOperations() {
        return java.util.stream.Stream.of(
                Arguments.of("Runnable", "void run()", "", "work.run()"),
                Arguments.of("Supplier<Integer>", "Integer get()", "return 1;", "work.get()"),
                Arguments.of("Callable<Integer>", "Integer call()", "return 1;", "work.call()"),
                Arguments.of("Consumer<Integer>", "void accept(Integer key)", "", "work.accept(id)"),
                Arguments.of("Function<Integer,String>", "String apply(Integer key)", "return \"\";", "work.apply(id)"),
                Arguments.of("Predicate<Integer>", "boolean test(Integer key)", "return true;", "work.test(id)"),
                Arguments.of("BiConsumer<Integer,Integer>", "void accept(Integer a, Integer b)", "", "work.accept(id, id)"));
    }

    @ParameterizedTest
    @MethodSource("functionalOperations")
    public void functionalContractsUseOnlyTheInstantiatedClass(String type, String signature, String output,
                                                               String callback) {
        for (String initialization : new String[]{"saved", "create()", "new %s()"}) {
            for (String name : new String[]{"Reader", "Local"}) {
                verify(WORKER.formatted(type, signature, output, name, initialization.formatted(name),
                        "for (int id : ids) { " + callback + "; }"), name.equals("Reader"));
            }
        }
    }

    @Test
    public void functionalReferenceDoesNotLoseItsAllocatedReceiver() {
        for (String name : new String[]{"Reader", "Local"}) {
            verify(WORKER.formatted("Function<Integer, String>", "String apply(Integer key)", "return \"\";",
                    name, "saved", "ids.stream().map(work::apply).toList();"), name.equals("Reader"));
        }
    }

    @Test
    public void conflictsAndReassignedWorkDoNotChooseAnUnrelatedImplementation() {
        String job = WORKER.formatted("Consumer<Integer>", "void accept(Integer value)", "", "Reader",
                "saved", "for (int id : ids) { work.accept(id); }");
        verify(job.replace("for (int id", "work = new Local(); for (int id"), false);
        verify(job.replace("public void accept(Integer value) {\n        repository", """
                        public void accept(Integer value) {}
                            public void accept(String value) {
                                repository"""), false);
    }
}
