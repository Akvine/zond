package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.QueryExecutionModeRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class QueryExecutionPrecisionTest {
    public List<Violation> check(String body) {
        return RuleTests.check(new QueryExecutionModeRule(), """
                class OrderDao {
                    private static final String READ = "select id from orders";
                    private static final String WRITE = "delete from orders where archived = true";
                    public void run(Connection connection, Statement stmt, EntityManager em, Session session,
                            JdbcTemplate jdbc, NamedParameterJdbcTemplate named, String dynamic) throws Exception {
                        %s
                    }
                }
                """.formatted(body));
    }

    @Test
    public void checksDirectJdbcIncludingGeneratedKeysOverloadsAndStatementFactories() {
        List<Violation> issues = check("""
                stmt.executeUpdate(READ, Statement.RETURN_GENERATED_KEYS);
                stmt.executeQuery(WRITE);
                connection.createStatement().executeLargeUpdate(READ + " for update");
                stmt.execute(WRITE);
                stmt.executeQuery(READ);
                stmt.executeUpdate(WRITE);
                """);
        assertThat(issues).extracting(Violation::line).containsExactly(6, 7, 8);
        assertThat(issues).extracting(Violation::ruleCode).containsOnly("jr:713");
    }

    @Test
    public void followsPreparedStatementsInsideTryAndStableAliases() {
        List<Violation> issues = check("""
                try (PreparedStatement ps = connection.prepareStatement(READ)) {
                    ps.executeUpdate();
                }
                PreparedStatement remove = connection.prepareStatement(WRITE);
                PreparedStatement alias = remove;
                alias.executeQuery();
                connection.prepareStatement("select count(*) from orders").executeLargeUpdate();
                connection.prepareStatement(WRITE).executeUpdate();
                """);
        assertThat(issues).extracting(Violation::line).containsExactly(7, 11, 12);
    }

    @Test
    public void followsJpaAndHibernateFluentCallsToTheActualExecutionSite() {
        List<Violation> issues = check("""
                Query q = em.createQuery("from Order o where o.id=:id").setParameter("id", 1);
                q.setMaxResults(1)
                        .executeUpdate();
                em.createNativeQuery(WRITE).getResultList();
                session.createQuery("update Order o set o.state='new'").setReadOnly(false).uniqueResult();
                em.createQuery("select o from Order o").getResultList();
                session.createMutationQuery("delete from Order").executeUpdate();
                """);
        assertThat(issues).extracting(Violation::line).containsExactly(8, 9, 10);
    }

    @Test
    public void usesTheOuterCommandAndOnlyTopLevelReturningClauses() {
        List<Violation> issues = check("""
                jdbc.update("with old as (delete from orders returning *) select count(*) from old");
                named.queryForList("with ids as (select id from orders) update orders set deleted=true", Map.of());
                jdbc.queryForMap("with old as (delete from orders returning *) insert into log select * from old");
                jdbc.queryForList("with ids as (select id from orders) delete from orders returning id");
                jdbc.update("with ids as (select id from orders) update orders set deleted=true");
                """);
        assertThat(issues).extracting(Violation::line).containsExactly(6, 7, 8);
    }

    @Test
    public void ignoresKeywordsInsideCommentsQuotedIdentifiersAndLiterals() {
        List<Violation> issues = check("""
                jdbc.queryForList("update orders set state='returning' /* output inserted.id */");
                stmt.executeQuery("delete from orders where \\"returning\\" = 1");
                jdbc.update("/* delete */ select 'into' as label");
                jdbc.queryForList("insert into orders(id) values (1) returning id");
                stmt.executeQuery("update orders set flag=1 output inserted.id where id=2");
                stmt.executeUpdate("select id into old_orders from orders");
                """);
        assertThat(issues).extracting(Violation::line).containsExactly(6, 7, 8);
    }

    @Test
    public void skipsDynamicReassignedUnknownAndMultiStatementCases() {
        assertThat(check("""
                stmt.executeUpdate(dynamic);
                jdbc.queryForList(WRITE + dynamic);
                stmt.executeQuery("delete from orders; select 1");
                em.createNativeQuery("update orders set x='unfinished").getSingleResult();
                Query query = em.createNativeQuery(WRITE);
                query = em.createNativeQuery(READ);
                query.getResultList();
                Other unrelated = other();
                unrelated.executeUpdate(READ);
                unrelated.queryForObject(WRITE, Long.class);
                unrelated.createQuery(READ).executeUpdate();
                unrelated.prepareStatement(READ).executeUpdate();
                em.createStoredProcedureQuery(WRITE).getResultList();
                """)).isEmpty();
    }
}
