package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.BeanPropertySqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.DaoQueryParameterMismatchRule;

public class NamedBindingPrecisionTest {
    private static final String DAO = """
            import org.springframework.jdbc.core.namedparam.*;
            import org.springframework.jdbc.core.RowMapper;
            import java.util.Map;
            public class Dao {
                public void run(NamedParameterJdbcTemplate jdbc, boolean enabled, Order order) {
                    %s
                }
            }
            record Address(int zone) {}
            record Order(Address address, List<Address> history) {}
            """;

    public record Address(int zone) {}
    public record Order(Address address, List<Address> history) {}

    private List<Violation> scan(String body) {
        return RuleTests.check(new DaoQueryParameterMismatchRule(), DAO.formatted(body));
    }

    @Test
    public void aMissingKeyAndAOneLetterTypoCanBeShownTogetherWithoutLeakingValues() {
        String source = DAO.formatted("""
                String sql = "update jobs set state=CAST(:state AS varchar) where duration < :timeoutSecons";
                MapSqlParameterSource args = new MapSqlParameterSource()
                        .addValue("timeoutSeconds", 91)
                        .addValue("state", "never-print-me");
                jdbc.update(sql, args);
                """);
        DaoQueryParameterMismatchRule rule = new DaoQueryParameterMismatchRule();
        assertThat(RuleTests.check(rule, source)).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains(":timeoutSecons", "timeoutSeconds").doesNotContain("never-print-me");
            assertThat(issue.confidenceOrDefault()).isEqualTo(Confidence.CONFIRMED);
            assertThat(issue.steps()).isEmpty();
        });
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(RuleTests.check(rule, source)).singleElement().satisfies(issue -> {
            assertThat(issue.steps()).extracting(Violation.Step::line).containsExactly(6, 8, 10);
            assertThat(issue.reportMessage()).doesNotContain("never-print-me");
        });
    }

    @Test
    public void neverSuggestsAnotherRequiredKeyOrAnAmbiguousReplacement() {
        assertThat(scan("""
                jdbc.update("update t set state=:state where id=:start", Map.of("state", 1));
                jdbc.update("update t set state=:owner", Map.of("owne", 1, "ownr", 2));
                jdbc.update("update t set state=:state", Map.of("state", 1, "stat", 2));
                """)).hasSize(2).allSatisfy(issue ->
                assertThat(issue.message()).doesNotContain("Похож", "похож", "ownr"));
    }

    @Test
    public void propertyPathsAreInterpretedByBeanSourcesButAreExactMapKeys() {
        String query = "select :address.zone + :history[0].zone";
        try (SingleConnectionDataSource data = new SingleConnectionDataSource("jdbc:h2:mem:", true)) {
            NamedParameterJdbcTemplate jdbc = new NamedParameterJdbcTemplate(data);
            Order order = new Order(new Address(9), List.of(new Address(3)));
            assertThat(jdbc.queryForObject(query, new BeanPropertySqlParameterSource(order), Integer.class))
                    .isEqualTo(12);
            assertThatThrownBy(() -> jdbc.queryForObject(query,
                    Map.of("address", order.address(), "history", order.history()), Integer.class))
                    .isInstanceOf(InvalidDataAccessApiUsageException.class);
        }
        assertThat(scan("""
                jdbc.queryForObject("select :address.zone + :history[0].zone",
                        new BeanPropertySqlParameterSource(order), Integer.class);
                jdbc.queryForObject("select :address.zone", Map.of("address.zone", 9), Integer.class);
                jdbc.queryForObject("select :address.zone", Map.of("address", 9), Integer.class);
                jdbc.queryForObject("select :missing.zone", new BeanPropertySqlParameterSource(order), Integer.class);
                """)).extracting(Violation::line).containsExactly(9, 10);
    }

    @Test
    public void methodCallbacksAreNotParameterSources() {
        try (SingleConnectionDataSource data = new SingleConnectionDataSource("jdbc:h2:mem:", true)) {
            NamedParameterJdbcTemplate jdbc = new NamedParameterJdbcTemplate(data);
            RowMapper<Integer> mapper = (rs, row) -> rs.getInt(1);
            assertThatThrownBy(() -> jdbc.query("select :code", mapper))
                    .isInstanceOf(InvalidDataAccessApiUsageException.class);
        }
        assertThat(scan("""
                RowMapper<Integer> mapper = (rs, row) -> rs.getInt(1);
                jdbc.query("select :code", mapper);
                jdbc.query("select :code", (rs, row) -> rs.getInt(1));
                jdbc.execute("select :code", statement -> statement.execute());
                jdbc.query("select :code", Map.of("code", 2), mapper);
                jdbc.query("select 4", mapper);
                """)).extracting(Violation::line).containsExactly(7, 8, 9);
    }

    @Test
    public void theHighConfidenceConclusionRequiresProofOfAllKeys() {
        assertThat(scan("""
                String sql = enabled ? "select :owner" : "select :code";
                jdbc.queryForList(sql, Map.of("code", 1));
                """)).singleElement().satisfies(issue ->
                assertThat(issue.confidenceOrDefault()).isNotEqualTo(Confidence.CONFIRMED));
        assertThat(scan("""
                MapSqlParameterSource params = new MapSqlParameterSource();
                configure(params);
                jdbc.queryForList("select :owner", params);
                """)).isEmpty();
    }

    @Test
    public void customNamesCannotAcquireJdbcOrJpaContracts() {
        String source = """
                class NamedParameterJdbcTemplate {}
                class JdbcTemplate {}
                class EntityManager {}
                class Connection {}
                class Client {
                    void run(NamedParameterJdbcTemplate n, JdbcTemplate j, EntityManager em, Connection c) {
                        n.update("update table set state=:id", Map.of("y", 1));
                        j.update("update table set state=?");
                        em.createQuery("select x from T x where x.id=:id").getResultList();
                        PreparedStatement statement = c.prepareStatement("select ?");
                        statement.executeQuery();
                    }
                }
                """;
        assertThat(RuleTests.check(new DaoQueryParameterMismatchRule(), source)).isEmpty();
    }

    @Test
    public void followsReadOnlyQueriesAndUnderstandsRemovalsAndTypeMetadata() {
        assertThat(scan("""
                MapSqlParameterSource args = new MapSqlParameterSource().addValue("tenant", 1);
                jdbc.queryForList("select :tenant", args);
                args.registerSqlType("name", java.sql.Types.VARCHAR);
                args.registerTypeName("name", "VARCHAR");
                jdbc.update("update t set name=:name where tenant=:tenant", args);
                args.addValue("name", "a");
                jdbc.queryForList("select :name", args);
                Map<String, Object> values = new java.util.HashMap<>();
                values.put("tenant", 3);
                jdbc.queryForList("select :tenant", values);
                values.remove("tenant");
                jdbc.queryForList("select :tenant", values);
                values.put("tenant", 3);
                if (enabled) { values.clear(); }
                jdbc.queryForList("select :tenant", values);
                values.clear();
                jdbc.queryForList("select :tenant", values);
                """)).extracting(Violation::line).containsExactly(10, 17, 22);
    }

    @Test
    public void escapesAndLaterChangesInRepeatedBlocksPrecludeProof() {
        assertThat(scan("""
                Map<String, Object> params = new java.util.HashMap<>();
                fill(params);
                jdbc.queryForList("select :key", params);
                Map<String, Object> args = new java.util.HashMap<>();
                while (enabled) {
                    if (args.isEmpty()) { args.put("key", "x"); }
                    jdbc.queryForList("select :key", args);
                    configure(args);
                }
                MapSqlParameterSource after = new MapSqlParameterSource();
                jdbc.queryForList("select 1", after);
                if (enabled) { after.addValue("key", "x"); }
                jdbc.queryForList("select :key", after);
                """)).isEmpty();
    }

    @Test
    public void anUnresolvedSimpleNameAloneDoesNotProveTheFrameworkContract() {
        String source = DAO.formatted("""
                jdbc.queryForList("select :owner", Map.of("user", 1));
                """).replace("import org.springframework.jdbc.core.namedparam.*;", "");
        assertThat(RuleTests.check(new DaoQueryParameterMismatchRule(), source))
                .singleElement().satisfies(issue ->
                        assertThat(issue.confidenceOrDefault()).isNotEqualTo(Confidence.CONFIRMED));
    }

    @Test
    public void theTemplateRejectsMixedPlaceholdersBeforeCallingTheDriver() {
        try (SingleConnectionDataSource data = new SingleConnectionDataSource("jdbc:h2:mem:", true)) {
            NamedParameterJdbcTemplate jdbc = new NamedParameterJdbcTemplate(data);
            assertThatThrownBy(() -> jdbc.queryForList("select :tenant, ?", Map.of("tenant", 1)))
                    .isInstanceOf(InvalidDataAccessApiUsageException.class).hasMessageContaining("mix");
        }
        assertThat(scan("""
                jdbc.queryForList("select :tenant, ?", Map.of("tenant", 1));
                jdbc.queryForList("select :tenant, ?", unknown());
                jdbc.batchUpdate("update t set a=? where t=:tenant", new Map[]{Map.of("tenant", 1)});
                jdbc.batchUpdate("update t set a=? where t=:tenant", new Map[0]);
                jdbc.queryForList("select ':fake', '?', :tenant::int /* ? */", Map.of("tenant", 1));
                jdbc.queryForList("select data ?? :key, tags ?| :values, ids ?& :a", source);
                """)).hasSize(3).allSatisfy(issue ->
                assertThat(issue.message()).contains("именован", "?"));
    }

    public static final class Link {
        public String getURL() {
            return "example";
        }
    }

    @Test
    public void nestedPropertiesAreCheckedOnlyWhenTheConcreteTypeIsKnown() {
        Order order = new Order(new Address(9), List.of(new Address(3)));
        BeanPropertySqlParameterSource source = new BeanPropertySqlParameterSource(order);
        assertThat(source.hasValue("address.Zone")).isTrue();
        assertThat(source.hasValue("history[0].zon")).isFalse();
        String body = """
                jdbc.queryForList("select :address.Zone", new BeanPropertySqlParameterSource(order));
                jdbc.queryForList("select :address.zon", new BeanPropertySqlParameterSource(order));
                jdbc.queryForList("select :history[0].zone", new BeanPropertySqlParameterSource(order));
                jdbc.queryForList("select :history[0].zon", new BeanPropertySqlParameterSource(order));
                """;
        assertThat(scan(body)).extracting(Violation::line).containsExactly(7, 9);
        String open = DAO.formatted(body).replace("record Address(int zone) {}",
                "class Address { public int getZone() { return 1; } }");
        assertThat(RuleTests.check(new DaoQueryParameterMismatchRule(), open)).isEmpty();
    }

    @Test
    public void springAlsoTriesChangingTheFirstCharacterOfEachProperty() {
        BeanPropertySqlParameterSource source = new BeanPropertySqlParameterSource(new Link());
        assertThat(source.hasValue("URL")).isTrue();
        assertThat(source.hasValue("uRL")).isTrue();
        assertThat(source.hasValue("url")).isFalse();
        String body = """
                jdbc.queryForList("select :uRL", new BeanPropertySqlParameterSource(new Link()));
                jdbc.queryForList("select :url", new BeanPropertySqlParameterSource(new Link()));
                jdbc.queryForList("select :uRL", Map.of("URL", 1));
                """;
        String code = DAO.formatted(body) + "final class Link { public String getURL() { return null; } }";
        assertThat(RuleTests.check(new DaoQueryParameterMismatchRule(), code))
                .extracting(Violation::line).containsExactly(7, 8);
    }

    @Test
    public void positionalMarkersAreInvalidEvenWithoutOtherNamesInTheNamedApi() {
        try (SingleConnectionDataSource data = new SingleConnectionDataSource("jdbc:h2:mem:", true)) {
            NamedParameterJdbcTemplate jdbc = new NamedParameterJdbcTemplate(data);
            assertThatThrownBy(() -> jdbc.queryForList("select cast(? as INT)", Map.of("id", 1)))
                    .isInstanceOf(InvalidDataAccessApiUsageException.class);
        }
        assertThat(scan("""
                jdbc.queryForList("select cast(? as INT)", Map.of("id", 1));
                jdbc.queryForList("select '?' /* ? */", Map.of());
                jdbc.queryForList("select f ?? 'x'", Map.of());
                """)).singleElement().satisfies(issue -> assertThat(issue.message()).contains("?"));
    }

    @Test
    public void evidencePointsToTheMissingParameterInTheTextBlockEvenIfACommentRepeatsIt() {
        String body = String.join("\n", "String sql = \"\"\"",
                "    select 1 /* :customer */",
                "    from t",
                "    where id=:customer",
                "    \"\"\";",
                "jdbc.queryForList(sql, Map.of(\"customr\", 3));");
        DaoQueryParameterMismatchRule rule = new DaoQueryParameterMismatchRule();
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(RuleTests.check(rule, DAO.formatted(body))).singleElement().satisfies(issue ->
                assertThat(issue.steps()).extracting(Violation.Step::line).containsExactly(9, 11, 11));
    }

    @Test
    public void aCustomSourceMayFillPropertiesInItsConstructor() {
        String code = """
                import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
                class MapSqlParameterSource extends org.springframework.jdbc.core.namedparam.MapSqlParameterSource {
                    public MapSqlParameterSource() {
                        addValue("tenant", 1);
                    }
                }
                class Client {
                    public void run(NamedParameterJdbcTemplate jdbc) {
                        jdbc.update("update t set id=:tenant", new MapSqlParameterSource());
                        jdbc.batchUpdate("update t set id=:tenant", new MapSqlParameterSource[]{
                            new MapSqlParameterSource()
                        });
                    }
                }
                """;
        assertThat(RuleTests.check(new DaoQueryParameterMismatchRule(), code)).isEmpty();
    }
}
