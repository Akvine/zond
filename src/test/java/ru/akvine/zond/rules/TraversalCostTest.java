package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.ListContainsInLoopRule;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;
import ru.akvine.zond.rules.performance.StreamInLoopRule;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

public class TraversalCostTest {
    private static final String PAGE = """
            import java.util.*;
            import org.springframework.data.domain.*;
            import org.springframework.data.jpa.repository.JpaRepository;
            interface Codes extends JpaRepository<String,Long> {}
            class Service {
                Codes codes;
                public void scan(List<String> known, int size) {
                    Pageable page = %s;
                    List<String> data = codes.findAll(page).getContent();
                    for (String id : data) {
                        known.contains(id);
                        codes.findById(Long.parseLong(id));
                    }
                }
            }
            """;

    public List<Violation> lookups(String body) {
        return RuleTests.check(new ListContainsInLoopRule(), body);
    }

    @Test
    public void helperPropagatesCostAndTheTwoInputsDoNotBecomeOneByName() {
        String body = """
                import java.util.*;
                class Probe {
                    boolean matches(List<Integer> data, Integer key) { return data.contains(key); }
                    void scan(List<Integer> rows, List<Integer> data) {
                        for (Integer row : rows) { matches(data, row); }
                    }
                }
                """;
        Violation different = lookups(body).getFirst();
        assertThat(different.message()).contains("O(N×M)");
        assertThat(different.evidence().basis()).isEqualTo(FindingEvidence.Kind.CALL_CHAIN);
        assertThat(different.evidence().origins()).isNotEmpty();
        assertThat(lookups(body.replace("matches(data, row)", "matches(rows, row)")).getFirst().message())
                .contains("O(N²)");
    }

    @ParameterizedTest
    @ValueSource(strings = {"PageRequest.of(0, 1)", "Pageable.ofSize(1)", "PageRequest.ofSize(1).next()",
            "PageRequest.of(2, Math.min(1, size))"})
    public void pageOfAtMostOneItemIsNotAnNPlusOne(String paging) {
        String body = PAGE.formatted(paging);
        assertThat(lookups(body)).isEmpty();
        assertThat(RuleTests.check(new RepositoryCallInLoopRule(), body)).isEmpty();
    }

    @Test
    public void twoRowsCanRepeatSqlButDoNotJustifyAQuadraticCostWarning() {
        String body = PAGE.formatted("PageRequest.ofSize(2)");
        assertThat(lookups(body)).isEmpty();
        assertThat(RuleTests.check(new RepositoryCallInLoopRule(), body)).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("2"));
        assertThat(lookups(PAGE.formatted("PageRequest.ofSize(25)"))).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("25×M"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Pageable.unpaged()", "PageRequest.ofSize(size)",
            "size > 0 ? PageRequest.ofSize(1) : Pageable.unpaged()"})
    public void dynamicOrUnpagedBranchHasNoHardLimit(String paging) {
        assertThat(lookups(PAGE.formatted(paging))).hasSize(1);
    }

    @Test
    public void ordinaryClassCannotIntroduceASpringDataContract() {
        assertThat(lookups(PAGE.formatted("PageRequest.ofSize(1)")
                .replace("interface Codes extends JpaRepository<String,Long> {}", """
                        class Codes {
                            Page<String> findAll(Pageable ignored) { return loadEverything(); }
                        }
                        """))).hasSize(1);
    }

    public List<Violation> cached(String key, String invalidation, String result) {
        String source = """
                import java.util.*;
                class Service {
                    void load(List<Integer> keys, List<String> rows) {
                        Map<Object, String> cache = new HashMap<>();
                        for (int id : keys) {
                            %s
                            cache.computeIfAbsent(%s, key -> %s(rows));
                        }
                        cache.clear();
                    }
                    String lookup(List<String> input) { return Integer.toString(input.stream().mapToInt(String::length).sum()); }
                    String missing(List<String> input) { input.stream().mapToInt(String::length).sum(); return null; }
                }
                """.formatted(invalidation, key, result);
        return RuleTests.check(new StreamInLoopRule(), source);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Math.floorMod(id, 4)", "id & 0x03", "id % 8", "id > 0", "id > 0 ? 11 : 42"})
    public void onlyASmallNumberOfSuccessfulCacheMissesIsPossible(String key) {
        assertThat(cached(key, "", "lookup")).isEmpty();
        assertThat(cached(key, "cache.clear();", "lookup")).hasSize(1);
        assertThat(cached(key, "", "missing")).hasSize(1);
    }

    @Test
    public void signedRemainderAndFloatingPointDoNotHaveTheSameBoundAsFloorMod() {
        assertThat(cached("Math.floorMod(id, 11)", "", "lookup")).isEmpty();
        assertThat(cached("id % 11", "", "lookup")).hasSize(1);
        assertThat(cached("((double) id / 10) % 4", "", "lookup")).hasSize(1);
        assertThat(cached("id & 0xff", "", "lookup")).hasSize(1);
    }

    @Test
    public void cacheMissCountAgreesWithObservedKeyDomain() {
        AtomicInteger hits = new AtomicInteger();
        Map<Integer, Integer> cache = new HashMap<>();
        for (int id = -500; id < 500; id++) {
            cache.computeIfAbsent(Math.floorMod(id, 11), value -> hits.incrementAndGet());
        }
        assertThat(hits).hasValue(11);
        cache.clear();
        hits.set(0);
        for (int id = -500; id < 500; id++) {
            cache.computeIfAbsent(id % 11, value -> hits.incrementAndGet());
        }
        assertThat(hits).hasValue(21);
    }
}
