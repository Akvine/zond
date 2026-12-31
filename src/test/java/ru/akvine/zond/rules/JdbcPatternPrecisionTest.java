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

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "jdbc.queryForList(sql, VALUE);",
            "jdbc.queryForList(sql, Long.class, VALUE);",
            "jdbc.queryForList(sql, new Object[]{VALUE});",
            "Object[] a={OLD}; Object[] b=a; b[0]=VALUE; jdbc.queryForList(sql,a);",
            "Object[] a={VALUE}; jdbc.queryForList(sql,a); a[0]=OLD;",
            "jdbc.query(sql,p->p.setString(1,VALUE),(row,n)->row.getLong(1));",
            "PreparedStatementSetter s=p->p.setObject(1,VALUE); jdbc.query(sql,s,(row,n)->row.getLong(1));",
            "jdbc.query(sql,p->{p.setString(1,OLD); p.clearParameters(); p.setString(1,VALUE);},(row,n)->row.getLong(1));",
            "client.sql(sql).param(VALUE).query(Long.class).list();",
            "client.sql(sql).param(1,VALUE).query(Long.class).list();",
            "client.sql(sql).params(List.of(VALUE)).query(Long.class).list();",
            "Object[] v={VALUE}; client.sql(sql).params(v).query(Long.class).list();",
            "try(PreparedStatement p=db.prepareStatement(sql)){p.setString(1,VALUE);p.executeQuery();p.setString(1,OLD);}",
            "PreparedStatement p=db.prepareStatement(sql);PreparedStatement q=p;p.setObject(1,OLD);q.setObject(1,VALUE);p.executeQuery();",
            "em.createNativeQuery(sql).setParameter(1,VALUE).getResultList();"
    })
    public void tracksPositionalBindingsBeforeExecution(String use) {
        checkValues("select id from invoices where code like ?", use);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "named.queryForList(sql, Map.of(\"q\",VALUE));",
            "named.queryForList(sql,new MapSqlParameterSource(\"q\",VALUE));",
            "named.queryForList(sql,new MapSqlParameterSource().addValue(\"q\",VALUE));",
            "Map<String,Object> args=new HashMap<>();args.put(\"q\",VALUE);named.queryForList(sql,args);",
            "Map<String,Object> args=new HashMap<>();args.put(\"q\",OLD);args.clear();args.put(\"q\",VALUE);named.queryForList(sql,args);",
            "Map<String,Object> a=new HashMap<>();Map<String,Object> b=a;a.put(\"q\",OLD);b.put(\"q\",VALUE);named.queryForList(sql,a);",
            "client.sql(sql).param(\"q\",VALUE).query(Long.class).list();",
            "JdbcClient.StatementSpec h=client.sql(sql);JdbcClient.StatementSpec s=h;s.param(\"q\",VALUE);h.query(Long.class).list();",
            "MapSqlParameterSource p=new MapSqlParameterSource();p.addValue(\"q\",VALUE);client.sql(sql).paramSource(p).query(Long.class).list();",
            "em.createNativeQuery(sql).setParameter(\"q\",VALUE).getResultList();"
    })
    public void tracksNamedStatementsAndAliases(String use) {
        checkValues("select id from invoices where code like :q", use);
    }

    public void checkValues(String sql, String statement) {
        for (boolean risk : new boolean[]{true, false}) {
            String prefix = "key + \"%\"";
            String suffix = "\"%\" + key";
            String usage = statement.replace("VALUE", risk ? suffix : prefix).replace("OLD", risk ? prefix : suffix);
            ScanContext context = query(sql, usage);
            assertThat(new LikeWithLeadingWildcardRule().checkContext(context)).as(usage).hasSize(risk ? 1 : 0);
        }
    }

    public ScanContext query(String sql, String usage) {
        return sample("""
                import java.sql.*;
                import java.util.*;
                class InvoiceLookup {
                    public static String mask(String input) { return "%%" + input + "%%"; }
                    public void fetch(String key, JdbcTemplate jdbc, NamedParameterJdbcTemplate named,
                                      JdbcClient client, Connection db, EntityManager em) throws Exception {
                        String sql = "%s";
                        %s
                    }
                }
                """.formatted(sql, usage));
    }

    @Test
    public void countsPositionsOutsideCommentsAndDoesNotMatchUnrelatedParameters() {
        String sql = "select id from invoices where label <> '?' and category=? /* :q ? */ and code like upper(?)";
        checkValues(sql, "jdbc.queryForList(sql,Long.class,OLD,VALUE);");
        checkValues(sql, "try(PreparedStatement p=db.prepareStatement(sql)){int i=1;"
                + "p.setString(i++,OLD);p.setString(i++,VALUE);p.executeQuery();}");
        assertThat(new LikeWithLeadingWildcardRule().checkContext(query(sql,
                "Object[] args={key,\"%\"+key}; prepare(args); jdbc.queryForList(sql,args);"))).isEmpty();
    }

    @Test
    public void supportsSymbolicTemplatesButDoesNotGuessAnUnknownPrefix() {
        String sql = "select id from invoices where code like ?";
        for (String pattern : new String[]{"\"_\"+key", "String.format(Locale.ROOT,\"%%%s%%\",key)",
                "new StringBuilder(\"%\").append(key).toString()", "mask(key)", "\"%%%s\".formatted(key)"}) {
            assertThat(new LikeWithLeadingWildcardRule().checkContext(query(sql, "jdbc.queryForList(sql," + pattern + ");")))
                    .as(pattern).hasSize(1);
        }
        for (String pattern : new String[]{"key", "key+\"%\"", "\"%s%%\".formatted(key)", "unknown(key)"}) {
            assertThat(new LikeWithLeadingWildcardRule().checkContext(query(sql, "jdbc.queryForList(sql," + pattern + ");")))
                    .as(pattern).isEmpty();
        }
    }
}
