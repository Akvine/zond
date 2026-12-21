package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.IncompatibleTypesRule;
import ru.akvine.zond.rules.performance.RelationContainsInLoopRule;
import ru.akvine.zond.rules.performance.RelationSizeInLoopRule;
import ru.akvine.zond.rules.resources.UnboundedExecutorRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class CollectionContextPrecisionTest {
    @Test
    public void checksEntityMappingsBeforeGuessingFromAPluralGetter() {
        List<SourceFile> files = RuleTests.project(Map.of(
                "DataResult.java", "@Data class DataResult { List<String> tags; }",
                "Order.java", """
                        @Entity class Order {
                            @Convert(converter = TagCodec.class) List<String> tags;
                            @OneToMany List<Line> lines;
                            public List<String> getTags() { return tags; }
                            public List<Line> getLines() { return lines; }
                        }
                        """,
                "Service.java", """
                        @Transactional class Service {
                            public void read(List<Order> orders, List<DataResult> found) {
                                for (DataResult result : found) { result.getTags().contains(target); }
                                orders.stream().filter(order -> order.getTags().contains(target)).toList();
                                orders.stream().filter(order -> order.getLines().contains(item)).toList();
                                for (Order order : orders) {
                                    log.info("{}", order.getTags().size());
                                    log.info("{}", order.getLines().size());
                                }
                            }
                        }
                        """));
        RelationContainsInLoopRule contains = new RelationContainsInLoopRule();
        RelationSizeInLoopRule size = new RelationSizeInLoopRule();
        assertThat(files.stream().flatMap(source -> contains.check(source).stream())).extracting(Violation::line)
                .containsExactly(5);
        assertThat(files.stream().flatMap(source -> size.check(source).stream())).extracting(Violation::line)
                .containsExactly(8);
    }

    @Test
    public void separatesConcreteDomainElementsFromInterfacesUnknownTypesAndPositions() {
        assertThat(RuleTests.lines(new IncompatibleTypesRule(), """
                class Pair { String name; }
                interface ProjectValue {}
                class Lookup {
                    public <T> void use(List<Pair> pairs, List<ProjectValue> values, List<T> any,
                                        List<Other> external, Map<Pair, String> mapping, String key) {
                        pairs.contains("text");
                        pairs.contains(key);
                        pairs.remove(0);
                        pairs.contains(new Pair());
                        mapping.get("key");
                        values.contains("text");
                        any.contains("text");
                        external.contains("text");
                    }
                }
                """)).containsExactly(6, 7, 10);
    }

    @Test
    public void poolLifecycleLowersConfidenceOnlyForTheActualTestField() {
        List<Violation> findings = RuleTests.check(new UnboundedExecutorRule(), Path.of("src/test/java/JobsTest.java"), """
                class JobsTest {
                    ExecutorService pool;
                    ExecutorService unclosed;
                    @BeforeEach public void prepare() {
                        pool = Executors.newFixedThreadPool(2);
                        unclosed = Executors.newFixedThreadPool(3);
                    }
                    @AfterEach public void cleanup() {
                        pool.shutdownNow();
                        ExecutorService unclosed = getOther();
                        unclosed.shutdown();
                    }
                    @Test public void execute() {
                        new Job(pool, unclosed).execute();
                    }
                }
                """);
        assertThat(findings).extracting(Violation::confidenceOrDefault)
                .containsExactly(Confidence.SUSPICION, Confidence.PROBABLE);
    }
}
