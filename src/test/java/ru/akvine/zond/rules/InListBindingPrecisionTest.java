package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.InListBindings;
import ru.akvine.zond.rules.performance.UnboundedInClauseRule;
import ru.akvine.zond.rules.support.SqlParameterBinding;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.InListVolumePrecisionTest.scan;

public class InListBindingPrecisionTest {
    private static final String JPA = """
            List<Long> ids=new ArrayList<>(keys());
            jakarta.persistence.Query q=em.createQuery("select i from Item i where i.id in :values");
            jakarta.persistence.Query other=q;
            other.setParameter("values",ids);
            """;

    @Test
    public void preservesCaseAndIgnoresTextSubqueriesAndPositionalJdbc() {
        String sql = """
                select * from ledger where code not in /* hint */ (:mixedCase)
                and owner in (select id from accounts where type=:ignored)
                and department in ?2 and x in (?) and title='in :fake'
                and "IN"=:column and flag=:mixedCase -- in :comment
                """;
        assertThat(InListBindings.parameters(sql)).extracting(SqlParameterBinding::key)
                .containsExactly("mixedCase", "");
        assertThat(InListBindings.parameters(sql)).extracting(SqlParameterBinding::index).containsExactly(-1, 1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "q.setMaxResults(2).getResultList();",
            "other.getSingleResult();",
            "q.setHint(\"org.hibernate.fetchSize\",8).getResultList();",
            "q.getResultList(); q.setParameter(\"values\", List.of(1L)); q.getResultList();",
            "q.setParameter(\"values\", List.of(1L)); other.setParameter(\"values\",keys()); q.getResultList();",
            "ids=List.of(1L); q.getResultList();",
            "List<Long> old=ids;ids=List.of(1L); old.addAll(keys()); q.getResultList();"
    })
    public void checksTheLastBindingOfEachExecution(String execution) {
        assertThat(scan(JPA + execution)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "q.setParameter(\"values\",List.of(1L));q.getResultList();",
            "List<Long> alias=ids; alias.clear(); alias.add(1L);q.getResultList();",
            "List<Long> alias=ids; if(alias.size()>8){return;} q.getResultList();",
            "ids.clear();q.getResultList();ids.addAll(keys());",
            "ids.clear();ids=new ArrayList<>();ids.addAll(keys());q.getResultList();"
    })
    public void avoidsReportingUnusedAndReplacedValues(String execution) {
        assertThat(scan(JPA + execution)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "named.queryForList(\"select * from ledger where id in (:ids)\", Map.of(\"ids\",ids));",
            "client.sql(\"select id from ledger where id in (:ids)\").param(\"ids\",ids).query(Long.class).list();",
            "em.createNativeQuery(\"select * from ledger where id not in (?1)\").setParameter(1,ids).getResultList();",
            "em.unwrap(org.hibernate.Session.class).createQuery(\"from Item i where i.id in :ids\",Item.class)"
                    + ".setParameterList(\"ids\",ids).list();",
            "MapSqlParameterSource p=new MapSqlParameterSource(\"ids\",ids);"
                    + "named.queryForList(\"select * from ledger where id in (:ids)\",p);"
    })
    public void checksOnlyTheCollectionThatIsExpanded(String execution) {
        String body = "List<Long> ids=keys(); " + execution;
        assertThat(scan(body)).hasSize(1);
        assertThat(scan(body.replace("keys()", "List.of(1L)"))).isEmpty();
    }

    @Test
    public void mutableViewsAndIndependentCopiesHaveDifferentLifetimes() {
        String statement = """
                List<Long> ids=new ArrayList<>(List.of(1L));
                List<Long> ref=ids;
                Map<String,Object> args=Map.of("keys", %s);
                ids=new ArrayList<>();
                ref.addAll(keys());
                named.queryForList("select id from ledger where id in (:keys)",args,Long.class);
                """;
        assertThat(scan(statement.formatted("ids"))).hasSize(1);
        assertThat(scan(statement.formatted("Collections.unmodifiableList(ids)"))).hasSize(1);
        assertThat(scan(statement.formatted("new ArrayList<>(ids)"))).isEmpty();
        assertThat(scan(statement.formatted("List.copyOf(ids)"))).isEmpty();
    }

    @Test
    public void reportsOncePerRealExecutionAndRedactsTheSqlAndBoundValues() {
        String source = InListVolumePrecisionTest.SERVICE.formatted(JPA + """
                q.setParameter("label","internal-value");
                q.getResultList();
                q.getResultList();
                """).replace("where i.id in", "where i.label=:label and i.id in");
        UnboundedInClauseRule rule = new UnboundedInClauseRule();
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        List<Violation> issues = RuleTests.check(rule, source);
        assertThat(issues).hasSize(2).allSatisfy(issue -> {
            assertThat(issue.message()).doesNotContain("internal-value", "i.label", "select i");
            assertThat(issue.steps()).extracting(Violation.Step::action).contains("Привязка параметра запроса");
            assertThat(issue.steps().toString()).doesNotContain("internal-value", "i.label", "select i");
        });
        assertThat(issues).extracting(Violation::line).doesNotHaveDuplicates();
    }
}
