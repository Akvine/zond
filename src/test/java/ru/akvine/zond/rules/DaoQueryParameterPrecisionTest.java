package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.DaoQueryParameterMismatchRule;
import ru.akvine.zond.rules.support.QueryParameters;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class DaoQueryParameterPrecisionTest {
    private final DaoQueryParameterMismatchRule rule = new DaoQueryParameterMismatchRule();

    public List<Violation> check(String body) {
        return RuleTests.check(rule, """
                class Orders {
                    private static final String BASE = "select id from orders ";
                    private static final String BY_ID = BASE + "where id = ?";
                    private static final String KEY = "id";
                    public void find(Connection connection, EntityManager em, JdbcTemplate jdbc,
                            NamedParameterJdbcTemplate named, long id, String sql, boolean enabled) throws Exception {
                        %s
                    }
                }
                """.formatted(body));
    }

    @Test
    public void preservesOffsetsAndSkipsCommentsCastsQuotesAndJsonOperators() {
        String sql = """
                SELECT ':ignored', 'it''s :ignored', ":column", $tag$ ?1 :inside $tag$,
                       body ?| array['first'], body ?& array['second'], body @? '$', body ?? 'key'
                FROM orders /* ?2 */ WHERE id=:id::bigint AND org=:id -- :not_real
                AND status=?2 AND type=? AND lang=:язык
                """;
        QueryParameters result = QueryParameters.parse(sql);
        assertThat(result.tokens()).extracting(QueryParameters.Token::value)
                .containsExactly(":id", ":id", "?2", "?", ":язык");
        for (QueryParameters.Token token : result.tokens()) {
            assertThat(sql.substring(token.offset())).startsWith(token.value());
        }
    }

    @Test
    public void checksIndexesBeforeExecutionAndHandlesConstantSql() {
        List<Violation> violations = check("""
                try (PreparedStatement ps = connection.prepareStatement(BY_ID)) {
                    ps.setLong(0, id);
                    ps.setNull(1 + 1, Types.BIGINT);
                    ps.executeQuery();
                }
                """);
        assertThat(violations).extracting(Violation::ruleCode).containsExactly("jr:710", "jr:710");
        assertThat(violations).extracting(Violation::line).containsExactly(8, 9);
        assertThat(violations.getFirst().message()).contains("?0");
        assertThat(violations.getLast().message()).contains("?2");
    }

    @Test
    public void detectsMissingParameterAtExecutionAndAfterClear() {
        List<Violation> violations = check("""
                try (PreparedStatement ps = connection.prepareStatement(BY_ID + " and status = ?")) {
                    ps.setLong(1, id);
                    ps.addBatch();
                    ps.setString(2, "NEW");
                    ps.addBatch();
                    ps.clearParameters();
                    ps.setString(2, "DONE");
                    ps.executeUpdate();
                }
                """);
        assertThat(violations).extracting(Violation::line).containsExactly(9, 14);
        assertThat(violations.getFirst().message()).contains("?2");
        assertThat(violations.getLast().message()).contains("?1");
    }

    @Test
    public void tracksTheDeclarationAndKeepsValuesAcrossRepeatedExecutions() {
        assertThat(check("""
                try (PreparedStatement ps = connection.prepareStatement(BY_ID)) {
                    ps.setLong(1, id);
                    ps.executeQuery();
                    ps.setLong(1, id + 1);
                    ps.executeQuery();
                }
                try (PreparedStatement ps = connection.prepareStatement(BASE)) {
                    ps.executeQuery();
                }
                """)).isEmpty();
    }

    @Test
    public void reportsUnknownNamesWithoutRepeatingTheSameTypoAtExecution() {
        List<Violation> issues = check("""
                em.createQuery("select o from Order o where o.id=:id", Order.class)
                        .setMaxResults(1)
                        .setParameter("orderId", id)
                        .getResultList();
                Query q = em.createNativeQuery("select id from orders where id=?1");
                q.setParameter(2, id);
                q.getSingleResult();
                """);
        assertThat(issues).hasSize(2);
        assertThat(issues.getFirst().message()).contains(":orderId");
        assertThat(issues.getLast().message()).contains("?2");
    }

    @Test
    public void handlesNamedAndNumberedQueriesThroughTheTerminalOperation() {
        List<Violation> violations = check("""
                TypedQuery<Order> query = em.createQuery("from Order o where o.id=:id and o.kind=:kind", Order.class);
                query.setParameter(KEY, id);
                query.setFirstResult(0).setMaxResults(10).getResultStream();
                em.createQuery("delete from Order o where o.id=?1 or o.parent.id=?1")
                        .setParameter(1, id).executeUpdate();
                em.createNativeQuery(BY_ID).getResultList();
                em.createNativeQuery(BY_ID).setParameter(1, id).getSingleResult();
                """);
        assertThat(violations).hasSize(2);
        assertThat(violations.getFirst().message()).contains(":kind").doesNotContain(":id");
        assertThat(violations.getLast().message()).contains("?1");
    }

    @Test
    public void keepsPostgresqlLiteralsAndOperatorsOutOfTheBindingCount() {
        assertThat(check("""
                em.createNativeQuery("select id from orders where id=:id::bigint or ref=:id /* :missing */")
                        .setParameter("id", id).getResultList();
                jdbc.queryForList("select '?' from orders where payload ?? 'type' and id=? -- ?2", id);
                jdbc.queryForList("select id from orders where payload ? 'type'");
                jdbc.queryForList("select $$ :value ? $$, '?', 'a''?' from orders where id=?", id);
                """)).isEmpty();
    }

    @Test
    public void distinguishesArgumentsFromResultTypesMappersAndExplicitArrays() {
        List<Violation> violations = check("""
                jdbc.update("update orders set state=? where id=?", id);
                jdbc.queryForObject(BY_ID, Long.class);
                jdbc.queryForList(BASE, Long.class, id);
                jdbc.query(BY_ID, (rs, row) -> rs.getLong(1), id);
                jdbc.queryForObject(BY_ID, new Object[]{id}, Long.class);
                jdbc.update("update orders set state=? where id=?", new Object[]{"A", id}, new int[]{12, 4});
                Object[] values = {id};
                jdbc.queryForMap(BY_ID + " and kind=?", values);
                jdbc.queryForList(BY_ID, Long.class, id);
                jdbc.queryForList(BY_ID, new byte[]{1, 2});
                """);
        assertThat(violations).extracting(Violation::line).containsExactly(7, 8, 9, 14);
    }

    @Test
    public void checksStatementSetterLambda() {
        List<Violation> violations = check("""
                jdbc.update("update orders set status=? where id=?", ps -> ps.setLong(2, id));
                jdbc.update("update orders set status=? where id=?", ps -> {
                    ps.setString(1, "NEW");
                    ps.setLong(2, id);
                });
                """);
        assertThat(violations).singleElement().satisfies(issue -> assertThat(issue.message()).contains("?1"));
    }

    @Test
    public void checksCastAndLocalStatementSettersWithoutMistakingRowMappersForSetters() {
        List<Violation> violations = check("""
                jdbc.update(BY_ID, (PreparedStatementSetter) ps -> ps.setLong(2, id));
                PreparedStatementSetter bind = ps -> ps.setLong(1, id);
                jdbc.query(BY_ID + " and status=?", bind, (rs, row) -> rs.getLong(1));
                jdbc.query(BY_ID, bind, (rs, row) -> rs.getLong(1));
                jdbc.query(BY_ID, rs -> rs.getLong(1), id);
                """);
        assertThat(violations).hasSize(2).allSatisfy(issue -> assertThat(issue.message()).contains("?2"));
    }

    @Test
    public void acceptsOnlyKnownEntryKeysAndIgnoresFluentEscapes() {
        List<Violation> violations = check("""
                String find = BASE + "where id=:id";
                named.queryForList(find, Map.ofEntries(Map.entry("number", id)));
                named.queryForList(find, Map.ofEntries(Map.entry(KEY, id)));
                named.queryForList(find, Map.ofEntries(dynamicEntry()));
                Query q = em.createQuery("from Order o where o.id=:id and o.kind=:kind");
                bindMissing(q.setParameter("id", id));
                q.getResultList();
                """);
        assertThat(violations).singleElement().satisfies(issue -> assertThat(issue.message()).contains(":id"));
    }

    @Test
    public void acceptsSupersetsAndFindsMistypedKeysInMapsAndSources() {
        List<Violation> violations = check("""
                String find = BASE + "where id=:id and kind=:kind";
                named.queryForObject(find, Map.of("id", id, "knd", "A"), Long.class);
                named.queryForList(find, Map.of(KEY, id, "kind", "A", "limit", 10));
                named.queryForList(find, new MapSqlParameterSource("kind", "A").addValue(KEY, id));
                MapSqlParameterSource params = new MapSqlParameterSource();
                params.addValue("kind", "A");
                named.queryForList(find, params);
                Map<String, Object> values = new HashMap<>();
                values.put("id", id);
                values.put("kind", "A");
                named.queryForList(find, values);
                named.queryForList(find, Collections.singletonMap("kind", "A"));
                """);
        assertThat(violations).extracting(Violation::line).containsExactly(8, 13, 18);
        assertThat(violations.getFirst().message()).contains(":kind");
        assertThat(violations.getLast().message()).contains(":id");
    }

    @Test
    public void skipsDynamicBindingAliasingReassignmentAndUnrelatedReceivers() {
        assertThat(check("""
                Query q = em.createQuery("from Order o where o.id=:id");
                helper(q);
                q.getResultList();
                Query replaced = em.createNativeQuery(BY_ID);
                replaced = external();
                replaced.getResultList();
                Query dynamic = em.createNativeQuery(BY_ID);
                dynamic.setParameter(index(), id);
                dynamic.getSingleResult();
                PreparedStatement ps = connection.prepareStatement(BY_ID);
                if (enabled) {
                    ps.setLong(1, id);
                } else {
                    ps.setNull(1, Types.BIGINT);
                }
                ps.executeQuery();
                named.queryForList(BASE + "where id=:id", Map.of(sql, id));
                MapSqlParameterSource options = new MapSqlParameterSource();
                bind(options);
                named.queryForList(BASE + "where id=:id", options);
                jdbc.queryForList(sql);
                jdbc.update(BY_ID + " and flag=?", args());
                Cache cache = cache();
                cache.update(BY_ID);
                cache.createQuery(BY_ID).getResultList();
                """)).isEmpty();
    }

    @Test
    public void avoidsGuessingWhenStatementEscapesOrParametersAreNotConsumed() {
        assertThat(check("""
                Query unexecuted = em.createNativeQuery(BY_ID);
                PreparedStatement ps = connection.prepareStatement(BY_ID);
                PreparedStatement alias = ps;
                alias.setObject(1, id);
                ps.executeQuery();
                jdbc.update(BY_ID, ps2 -> bind(ps2));
                """)).isEmpty();
    }
}
