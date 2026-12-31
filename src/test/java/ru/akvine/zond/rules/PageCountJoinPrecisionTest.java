package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.PageCountWithJoinsRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.JpaFetchFixtures.CURRENT;
import static ru.akvine.zond.rules.JpaFetchFixtures.OLD;
import static ru.akvine.zond.rules.JpaFetchFixtures.scan;
import static ru.akvine.zond.rules.JpaFetchFixtures.service;

public class PageCountJoinPrecisionTest {
    private static final String METHOD = "public Page<Ledger> report(Pageable page);";
    private static final String HEAD = "select e from Entry e ";
    private static final String STATUS = "left join e.status s";

    public static String derived(String tail) {
        return "@Query(\"" + HEAD + tail + "\")" + METHOD;
    }

    public static String explicit(String count) {
        return "@Query(value=\"" + HEAD + "\",countQuery=\"" + count + "\")" + METHOD;
    }

    public static List<Violation> inspect(String method, String build) {
        return scan(new PageCountWithJoinsRule(), method, build);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "left join e.status", "left outer join e.status as s", "left join e.status s order by s.cost",
            "left join e.status s where e.id>42", "left join e.status s left join e.detail d"
    })
    public void recognizesProviderPruningOfUnusedToOneJoins(String suffix) {
        assertThat(inspect(derived(suffix), CURRENT)).isEmpty();
        assertThat(inspect(derived(suffix), OLD)).singleElement().satisfies(finding -> {
            assertThat(finding.message()).contains("'e.status'").doesNotContain("e.detail");
            assertThat(finding.confidence()).isNull();
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "join e.status s", "left join e.detail d", "left join e.status s where s.cost>25",
            "left join e.status s where e.status.cost>25", "left join e.status s join s.history h",
            "left join e.status s where exists (select a from Account a where a.cost=s.cost)",
            "left join e.status s group by e.id", "left join e.status s on s.cost>0 where s.id is null"
    })
    public void doesNotAlterMultiplicityOrRemoveARequiredAlias(String suffix) {
        assertThat(inspect(derived(suffix), OLD)).isEmpty();
        assertThat(inspect(derived(suffix), CURRENT)).isEmpty();
    }

    @Test
    public void predicateCanForceAnOtherwisePrunedJoin() {
        assertThat(inspect(derived(STATUS + " on s.cost>10"), CURRENT)).hasSize(1);
        assertThat(inspect(derived(STATUS + " on s.cost>10 where s.cost is null"), CURRENT)).isEmpty();
    }

    @Test
    public void distinctRootAllowsRemovalOfOnlyTheUnusedNestedCollection() {
        String suffix = " from Entry e left join e.status s left join s.history h";
        String count = "select count(distinct e)" + suffix;
        assertThat(inspect(explicit(count), CURRENT)).singleElement().satisfies(finding ->
                assertThat(finding.message()).contains("'s.history'").doesNotContain("'e.status'"));
        assertThat(inspect(explicit("select count(e)" + suffix), CURRENT)).isEmpty();
        assertThat(inspect(explicit("select count(distinct h)" + suffix), OLD)).isEmpty();
        assertThat(inspect(explicit(count + " where h.cost>0"), OLD)).isEmpty();
    }

    @Test
    public void checksOnlyTheActualCountExpression() {
        String plain = "select count(e) from Entry e";
        String query = explicit(plain).replace(HEAD + "\"", HEAD + STATUS + "\"");
        assertThat(inspect(query, OLD)).isEmpty();
        assertThat(inspect(explicit(plain + " " + STATUS), OLD)).hasSize(1);
        assertThat(inspect(explicit("select count(s) from Entry e " + STATUS), OLD)).isEmpty();
        assertThat(inspect(derived(STATUS).replace("Page<", "Slice<"), OLD)).isEmpty();
        assertThat(inspect(derived(STATUS).replace("Page<", "List<"), OLD)).isEmpty();
        assertThat(inspect(derived("left join fetch e.status"), OLD)).isEmpty();
    }

    @Test
    public void derivesVersionFromStarterUnlessExplicitDependencyOverridesIt() {
        String starter = """
                plugins { id 'org.springframework.boot' version '3.4.4' }
                dependencies {
                    implementation 'org.springframework.boot:spring-boot-starter-data-jpa'
                }
                """;
        assertThat(inspect(derived(STATUS), starter)).isEmpty();
        assertThat(inspect(derived(STATUS), starter + OLD)).hasSize(1);
        assertThat(inspect(derived(STATUS), starter.replace("3.4.4", "2.7.17"))).hasSize(1);
    }

    @Test
    public void distinguishesMissingBuildEvidenceAndKnownUnpagedCall() {
        String read = "return repo.report(PageRequest.of(0,size));";
        PageCountWithJoinsRule rule = new PageCountWithJoinsRule();
        assertThat(RuleTests.check(rule, service(derived(STATUS), read))).singleElement().satisfies(finding -> {
            assertThat(finding.confidence()).isEqualTo(Confidence.SUSPICION);
            assertThat(finding.message()).contains("Версия ORM");
        });
        String all = "return repo.report(Pageable.unpaged());";
        assertThat(RuleTests.check(rule, service(derived(STATUS), all))).isEmpty();
    }
}
