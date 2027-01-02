package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import ru.akvine.zond.rules.exceptions.SingleResultWithoutHandlingRule;
import ru.akvine.zond.rules.security.SqlConcatenationRule;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class DynamicRowCountPrecisionTest {
    private final SingleResultWithoutHandlingRule rule = new SingleResultWithoutHandlingRule();

    @Test
    public void verifiesTheEmptyTableContractAgainstJdbc() throws SQLException {
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:")) {
            JdbcTemplate jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            jdbc.execute("create table purchases (customer varchar(80))");
            String count = "select count(*) from purchases where lower(customer) like ?";
            assertThat(jdbc.queryForObject(count, Long.class, "%value%")).isEqualTo(0L);
            assertThatThrownBy(() -> jdbc.queryForObject(count + " group by customer", Long.class, "%value%"))
                    .isInstanceOf(EmptyResultDataAccessException.class);
            assertThatThrownBy(() -> jdbc.queryForObject(count + " having count(*) > 0", Long.class, "%value%"))
                    .isInstanceOf(EmptyResultDataAccessException.class);
        }
    }

    @Test
    public void quotedFilterDoesNotChangeTheAggregateShapeAndIsStillAnUnsafeConcatenation() {
        String source = """
                @RestController class Counts {
                    @GetMapping public long purchases(@RequestParam String text) {
                        String sql = "select count(*) from purchases where lower(customer) like '" + pattern(text) + "'";
                        return jdbc.queryForObject(sql, Long.class);
                    }
                    private static String pattern(String value) {
                        return "%" + value.toLowerCase() + "%";
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(new SqlConcatenationRule(), source)).containsExactly(3);
        for (String tail : new String[]{" GROUP BY customer", " HAVING COUNT(*) > 0", " LIMIT 0"}) {
            assertThat(RuleTests.lines(rule, source.replace("+ \"'\"", "+ \"'" + tail + "\""))).containsExactly(4);
        }
    }

    @Test
    public void keepsUnknownSqlAndCanRecognizeLiteralValuesAcrossPathsAndFormats() {
        assertThat(RuleTests.lines(rule, """
                class Counts {
                    public void run(String name, String tail, boolean grouped, long id) {
                        String base = "select count(*) from purchases where customer='";
                        jdbc.queryForObject(base + name + "'", Long.class);
                        jdbc.queryForObject(base + name + "'" + tail, Long.class);
                        jdbc.queryForObject("select count(*) from purchases " + tail, Long.class);
                        jdbc.queryForObject(base + name + "' /* " + tail + " */", Long.class);
                        jdbc.queryForObject(base + name + "' -- " + tail, Long.class);
                        jdbc.queryForObject(base + name + (grouped ? "' group by customer" : "'"), Long.class);
                        jdbc.queryForObject("select max(id) from purchases where customer='%s'".formatted(name), Long.class);
                        jdbc.queryForObject("select id from purchases where customer='" + name + "'", Long.class);
                        jdbc.queryForObject("select count(*) from purchases where id = " + id, Long.class);
                        jdbc.queryForObject("select count(*) from purchases offset " + id, Long.class);
                        em.createQuery("select count(p) from Purchase p where p.customer = '" + name + "'").getSingleResult();
                        em.createQuery("select count(p) from Purchase p where p.customer = '" + name + "'")
                                .setFirstResult(1).getSingleResult();
                    }
                }
                """)).containsExactly(5, 6, 7, 8, 9, 11, 13, 15);
    }

    @Test
    public void onlySubstitutesClosedCallsAndChecksEveryPossibleArgument() {
        String source = """
                class Counts {
                    private long total(String source) {
                        return jdbc.queryForObject("SELECT COUNT(*) FROM " + source, Long.class);
                    }
                    public long both() {
                        return total("purchases") + total("items");
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("items", "items GROUP BY id"))).containsExactly(3);
        assertThat(RuleTests.lines(rule, source.replace("private long", "public long"))).containsExactly(3);
        assertThat(RuleTests.lines(rule, source.replace("public long both()", """
                    public void callback() {
                        publish(this::total);
                    }
                    public long both()
                """))).containsExactly(3);
        String fixture = source.replace("private long", "protected long").replace("class Counts", "abstract class Counts");
        assertThat(RuleTests.checkProject(rule, Map.of("src/test/java/Counts.java", fixture))).isEmpty();
        assertThat(RuleTests.checkProject(rule, Map.of("src/main/java/Counts.java", fixture))).hasSize(1);
    }

    @Test
    public void distinguishesAnExplicitForwardingContractFromAnAccidentallyEmptyResult() {
        assertThat(RuleTests.lines(rule, """
                class Queries {
                    public Object queryForObject(String sql) throws DataAccessException {
                        return queryForObject(sql, String.class);
                    }
                    public Map getRow(String sql) throws DataAccessException {
                        return Objects.requireNonNull(jdbc.queryForObject(sql, mapper));
                    }
                    public Object find(String sql) throws DataAccessException {
                        return Optional.ofNullable(jdbc.queryForObject(sql, String.class));
                    }
                    public Object postprocess(String sql) throws DataAccessException {
                        Object result = jdbc.queryForObject(sql, mapper);
                        return result == null ? otherwise() : result;
                    }
                    public Object read(String sql) throws Exception {
                        return jdbc.queryForObject(sql, mapper);
                    }
                    public Object findName() throws DataAccessException {
                        return jdbc.queryForObject("select name from purchases where id=?", String.class, id);
                    }
                }
                """)).containsExactly(9, 12, 16, 19);
    }

    @Test
    public void onlyExplainsOptionalWhenItsOfNullableActuallyWrapsTheResult() {
        String source = """
                class Queries {
                    public Object plain() {
                        return jdbc.queryForObject("select total from invoices", Long.class);
                    }
                    public Object wrapped() {
                        return Optional.ofNullable(jdbc.queryForObject("select total from invoices", Long.class));
                    }
                }
                """;
        assertThat(RuleTests.check(rule, source)).hasSize(2).satisfiesExactly(
                plain -> assertThat(plain.message()).doesNotContain("Optional"),
                wrapped -> assertThat(wrapped.message()).contains("Optional.ofNullable"));
    }
}
