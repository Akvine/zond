package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.MultipleWritesWithoutTransactionRule;
import ru.akvine.zond.rules.performance.RequiresNewInLoopRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class TransactionDispatchPrecisionTest {
    private static final String STORES = """
            import java.util.*;
            interface Store { void write(); }
            class Memory implements Store { public void write() {} }
            class Cached implements Store { public void write() {} }
            class Persistent implements Store {
                @Transactional(propagation = Propagation.REQUIRES_NEW)
                public void write() {}
            }
            """;

    @Test
    public void fixedContentsDetermineWhichImplementationsCanActuallyRun() {
        String source = STORES + """
                class Use {
                    @Test void iterate() {
                        stores().forEach((key, store) -> store.write());
                    }
                    private Map<String, Store> stores() {
                        Map<String, Store> out = new LinkedHashMap<>();
                        out.put("a", new Memory());
                        out.put("b", new Cached());
                        return out;
                    }
                }
                """;
        assertThat(scan(source)).isEmpty();
        assertThat(scan(source.replace("new Cached()", "new Persistent()"))).hasSize(1);
        assertThat(scan(source.replace("new Cached()", "providedStore()"))).hasSize(1);
        assertThat(scan(source.replace("return out;", "extend(out); return out;"))).hasSize(1);
    }

    @Test
    public void handlesMapValuesAndListElementsWithoutAssumingThatSmallMeansSafe() {
        String source = STORES + """
                class Use {
                    void run() {
                        for (Store store : List.of(new Cached(), new Memory())) { store.write(); }
                        Map.of("a", new Cached(), "b", new Memory()).forEach((key, store) -> store.write());
                        for (Store store : List.of(new Persistent(), new Memory())) { store.write(); }
                    }
                }
                """;
        assertThat(scan(source)).extracting(Violation::line).containsExactly(13);
    }

    @Test
    public void boundedRetryWithUnknownProviderRemainsAConditionalRisk() {
        String source = STORES + """
                class Use {
                    static final int LIMIT = 3;
                    void trySeveralTimes(Store store) {
                        for (int attempt = 0; attempt < LIMIT; attempt++) {
                            store.write();
                            if (done()) { return; }
                        }
                    }
                }
                """;
        assertThat(scan(source)).singleElement().satisfies(item -> {
            assertThat(item.confidence()).isEqualTo(Confidence.SUSPICION);
            assertThat(item.message()).contains("REQUIRES_NEW", "реализаций", "до 3");
        });
    }

    @Test
    public void distinguishesExclusiveWritesFromASecondWriteInAFailureHandler() {
        String source = """
                @Service class Jobs {
                    void independent(boolean expired) {
                        if (expired) { jobRepository.delete(job); throw new Expired(); }
                        jobRepository.save(job);
                    }
                    void combined(boolean expired, boolean last) {
                        if (expired) { jobRepository.delete(job); throw new Expired(); }
                        jobRepository.save(job);
                        if (last) { discard(); throw new Expired(); }
                    }
                    private void discard() { jobRepository.delete(job); }
                }
                """;
        assertThat(RuleTests.check(new MultipleWritesWithoutTransactionRule(), source)).singleElement()
                .satisfies(item -> assertThat(item.message()).contains("combined", "save", "delete", "отката"));
    }

    private List<Violation> scan(String source) {
        return RuleTests.check(new RequiresNewInLoopRule(), source);
    }
}
