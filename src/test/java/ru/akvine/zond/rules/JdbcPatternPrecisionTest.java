package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.performance.FunctionOnColumnInWhereRule;
import ru.akvine.zond.rules.performance.LikeWithLeadingWildcardRule;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class JdbcPatternPrecisionTest {
    private static final String DAO = """
            class Products {
                NamedParameterJdbcTemplate jdbc;
                void search(String key, boolean a, boolean b, boolean c, boolean d) {
                    StringBuilder where = new StringBuilder(" where active = true");
                    MapSqlParameterSource parameters = new MapSqlParameterSource();
                    if (key != null) {
                        where.append(" and lower(name) like lower(:search)");
                        parameters.addValue("search", "%" + key + "%");
                    }
                    if (a) { where.append(" and price > 0"); }
                    if (b) { where.append(" and amount < 20"); }
                    if (c) { where.append(" and approved = true"); }
                    if (d) { where.append(" and available = true"); }
                    jdbc.queryForObject("select count(*) from products" + where, parameters, Long.class);
                    jdbc.query("select * from products" + where, parameters, mapper);
                }
            }
            """;

    @Test
    public void oneProblemAtBindingForBothCountAndContent() {
        ScanContext context = sample(DAO);
        assertThat(new FunctionOnColumnInWhereRule().checkContext(context)).isEmpty();
        assertThat(new LikeWithLeadingWildcardRule().check(context.sources().getFirst()))
                .singleElement().satisfies(issue -> assertThat(issue.line()).isEqualTo(8));
    }

    @Test
    public void keepsFunctionCheckForPrefixSearch() {
        ScanContext context = sample(DAO.replace("\"%\" + key", "key"));
        assertThat(new FunctionOnColumnInWhereRule().checkContext(context)).isNotEmpty();
        assertThat(new LikeWithLeadingWildcardRule().check(context.sources().getFirst())).isEmpty();
    }

    @Test
    public void unknownOrOverwrittenBindingDoesNotProveSubstringSearch() {
        for (String action : new String[]{"prepare(parameters);", "parameters.addValue(\"search\", key);"}) {
            ScanContext context = sample(DAO.replace("if (a)", action + " if (a)"));
            assertThat(new FunctionOnColumnInWhereRule().checkContext(context)).isNotEmpty();
            assertThat(new LikeWithLeadingWildcardRule().check(context.sources().getFirst())).isEmpty();
        }
    }

    @Test
    public void anotherParameterAndCommentAreUnrelated() {
        ScanContext context = sample(DAO.replace("like lower(:search)", "like lower(:other) /* like :search */"));
        assertThat(new FunctionOnColumnInWhereRule().checkContext(context)).isNotEmpty();
        assertThat(new LikeWithLeadingWildcardRule().check(context.sources().getFirst())).isEmpty();
    }
}
