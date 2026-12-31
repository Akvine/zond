package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.DeepOffsetPaginationRule;
import ru.akvine.zond.rules.performance.OffsetPaginationRule;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

public class OffsetCostPrecisionTest {
    private static final String PROGRAM = """
            import java.sql.*;
            import java.util.*;
            import java.util.stream.*;
            import org.springframework.data.domain.*;
            import org.springframework.jdbc.core.JdbcTemplate;
            import org.springframework.jdbc.core.namedparam.*;
            import org.springframework.jdbc.core.simple.JdbcClient;
            class Export {
                public void run(int total, Connection db, JdbcTemplate jdbc, NamedParameterJdbcTemplate named,
                                JdbcClient client, String filter, String sort) throws Exception {
                    String sql="select id from ledger order by id limit ? offset ?";
                    String query="select id from ledger order by id limit :size offset :start";
                    %s
                }
            }
            """;
    private static final Pattern STEPS = Pattern.compile("scanCount: (\\d+)");

    public static List<Violation> scan(String code) {
        return RuleTests.check(new DeepOffsetPaginationRule(), PROGRAM.formatted(code));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "jdbc.queryForList(sql, Long.class, 16, page*16);",
            "int start=16*page; int saved=start; jdbc.queryForList(sql,16,saved);",
            "jdbc.queryForList(sql,new Object[]{16,page*16});",
            "jdbc.query(sql,(rs,row)->rs.getLong(1),16,page*16);",
            "named.queryForList(query,Map.of(\"start\",16*page,\"size\",16));",
            "named.queryForList(query,new MapSqlParameterSource(\"start\",16*page).addValue(\"size\",16));",
            "client.sql(query).param(\"size\",16).param(\"start\",16*page).query(Long.class).list();",
            "client.sql(sql).param(16).param(page*16).query(Long.class).list();",
            "jdbc.queryForList(\"select id from ledger limit ?, ?\",page*16,16);",
            "jdbc.queryForList(\"select id from ledger offset ? rows fetch first ? rows only\",page*16,16);",
            "jdbc.queryForList(\"select id from ledger limit 16 offset cast(? as bigint)\",page*16);",
            "jdbc.queryForList(\"select id from ledger limit 16 offset (16 * ?)\",page);",
            "jdbc.queryForList(\"select id from ledger limit 16 offset greatest(0,?)\",page*16);",
            "jdbc.queryForList(\"select id from ledger limit 16 offset coalesce(?,0)\",page*16);",
            "jdbc.queryForList(\"select id from ledger order by \"+sort+\" limit ? offset ?\",16,page*16);",
            "named.queryForList(\"select id from ledger \"+filter+\" limit :size offset :start\",Map.of(\"start\",page,\"size\",1));",
            "jdbc.queryForList(\"select id from ledger limit 16 offset \"+(page*16));",
            "jdbc.queryForList(\"select id from ledger limit 16 offset %d\".formatted(page*16));",
            "jdbc.queryForList(String.format(\"select id from ledger limit %d, 16\",page*16));",
            "StringBuilder text=new StringBuilder(\"select id from ledger limit 16 offset \");text.append(page*16);jdbc.queryForList(text.toString());"
    })
    public void offsetUsesTheBoundParameterAndNotItsPositionInTheJavaCall(String operation) {
        assertThat(scan("for (int page=0;page<total;page++) {" + operation + "}")).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "jdbc.queryForList(sql,16,0);",
            "jdbc.queryForList(sql,16,page%2);",
            "jdbc.queryForList(sql,page*16,0);",
            "jdbc.queryForList(sql,16,Math.min(16,page*16));",
            "jdbc.queryForList(\"select id from ledger where id>? order by id limit ?\",page*16,16);",
            "jdbc.queryForList(\"select id from ledger limit 16 offset (0 * ?)\",page);",
            "jdbc.queryForList(\"select id from ledger limit 16 offset mod(?,16)\",page);",
            "jdbc.queryForList(\"select id from ledger limit 16 offset least(?,16)\",page);",
            "jdbc.queryForList(\"select id from ledger /* offset ? */ order by id limit ?\",page);",
            "jdbc.queryForList(\"select id from ledger where 'offset ?' is not null limit ?\",page);",
            "String sqlText=\"select id from ledger limit ? offset ?\";",
            "if(page==1){jdbc.queryForList(sql,16,page*16);}",
            "repo.findAll(PageRequest.ofSize(page+1));",
            "repo.findAll(PageRequest.of(page,16).first());",
            "Pageable unused=PageRequest.of(page,16);repo.findAll(PageRequest.of(0,16));"
    })
    public void firstPageBoundedValuesKeysetAndNonQueriesDoNotTrigger(String operation) {
        assertThat(scan("for (int page=0;page<total;page++) {" + operation + "}")).isEmpty();
    }

    @Test
    public void actualStatementAndBindingTimeMatterIncludingThePreviousIteration() {
        String body = """
                try (PreparedStatement p=db.prepareStatement(sql)) {
                    PreparedStatement saved=p;
                    p.setInt(1,16);
                    p.setInt(2,0);
                    for (int page=0;page<total;page++) {
                        %s
                    }
                }
                """;
        String update = "saved.setLong(2,page*16);";
        String run = "try(ResultSet res=p.executeQuery()){res.next();}";
        String clear = "p.setInt(2,0);";
        assertThat(scan(body.formatted(update + run))).hasSize(1);
        assertThat(scan(body.formatted(run + update))).hasSize(1);
        assertThat(scan(body.formatted(update + run + clear + run))).hasSize(1);
        assertThat(scan(body.formatted(update + clear + run))).isEmpty();
        assertThat(scan(body.formatted(clear + run + update))).isEmpty();
        assertThat(scan(body.formatted(update + "p.clearParameters();p.setInt(1,16);" + clear + run))).isEmpty();
    }

    @Test
    public void hibernateReadsTheFinalOffsetOfTheSameQuery() {
        String body = """
                jakarta.persistence.Query q=em.createQuery("select x from Entry x order by x.id").setMaxResults(16);
                jakarta.persistence.Query other=em.createQuery("select x from Entry x order by x.id").setMaxResults(16);
                jakarta.persistence.Query alias=q;
                for(int page=0;page<total;page++) {
                    %s
                }
                """;
        String offset = "alias.setFirstResult(page*16);";
        assertThat(scan(body.formatted(offset + "q.getResultList();"))).hasSize(1);
        assertThat(scan(body.formatted(offset + "other.getResultList();"))).isEmpty();
        assertThat(scan(body.formatted(offset + "q.setFirstResult(0).getResultList();"))).isEmpty();
        assertThat(scan(body.formatted(offset) + "q.getResultList();")).isEmpty();
    }

    @Test
    public void immutablePagesNeedAnActualAdvanceAndAnActiveConsumer() {
        String code = """
                Pageable selected=PageRequest.ofSize(32);
                for (int i=0;i<total;i++) {
                    repo.findAll(selected);
                    %s
                }
                """;
        assertThat(scan(code.formatted("selected=selected.next();"))).hasSize(1);
        assertThat(scan(code.formatted("selected.next();"))).isEmpty();
        assertThat(scan("IntStream.range(0,total).forEach(i->repo.findAll(PageRequest.of(i,32)));")).hasSize(1);
        assertThat(scan("IntStream.range(0,total).mapToObj(i->repo.findAll(PageRequest.of(i,32)));")).isEmpty();
    }

    @Test
    public void tracesRequireAnExplicitSettingAndPointFromTheCounterToTheDao() {
        Map<String, String> files = Map.of("Exporter.java", """
                class Exporter {
                    public void dump(Loader batches, int n) {
                        int skip = 0;
                        while (skip < n) {
                            batches.load(skip);
                            skip += 32;
                        }
                    }
                }
                """, "Loader.java", """
                class Loader {
                    private Dao dao;
                    public void load(int skip) {
                        dao.fetch(skip);
                    }
                }
                """, "Dao.java", """
                class Dao {
                    public void fetch(int offset) {
                        em.createQuery("select x from SecretSource x order by x.id")
                            .setMaxResults(32)
                            .setFirstResult(offset)
                            .getResultList();
                    }
                }
                """);
        DeepOffsetPaginationRule rule = new DeepOffsetPaginationRule();
        List<Violation> findings = RuleTests.checkProject(rule, files);
        assertThat(findings).singleElement().satisfies(finding -> {
            assertThat(finding.steps()).isEmpty();
            assertThat(finding.message()).doesNotContain("SecretSource");
        });
        assertThat(RuleTests.checkProject(new OffsetPaginationRule(), files)).isEmpty();
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        List<Violation> detailed = RuleTests.checkProject(rule, files);
        assertThat(detailed).singleElement().satisfies(finding -> {
            assertThat(finding.line()).isEqualTo(5);
            assertThat(finding.steps()).extracting(step -> step.file().getFileName().toString() + "#" + step.line())
                    .containsExactly("Exporter.java#4", "Exporter.java#6", "Exporter.java#5", "Loader.java#4",
                            "Dao.java#5", "Dao.java#6");
            assertThat(finding.steps()).extracting(Violation.Step::action).noneMatch(label -> label.contains("SecretSource"));
        });
    }

    @Test
    public void h2PlanDistinguishesWholeTraversalFromAKeyCursor() throws SQLException {
        try (Connection db = DriverManager.getConnection("jdbc:h2:mem:offsetCost");
             Statement setup = db.createStatement()) {
            setup.execute("create table ledger (id bigint primary key)");
            setup.execute("insert into ledger select x from system_range(1,4096)");
            String offset = "select id from ledger order by id limit 16 offset ?";
            String key = "select id from ledger where id > ? order by id limit 16";
            assertThat(scans(db, offset, 32)).isGreaterThan(scans(db, offset, 8) * 8);
            assertThat(scans(db, key, 32)).isLessThan(scans(db, key, 8) * 8);
            String source = "for(int i=0;i<total;i++){jdbc.queryForList(\"%s\",i*16);}";
            assertThat(scan(source.formatted(offset))).hasSize(1);
            assertThat(scan(source.formatted(key))).isEmpty();
        }
    }

    public static long scans(Connection db, String sql, int pages) throws SQLException {
        long steps = 0;
        try (PreparedStatement statement = db.prepareStatement("explain analyze " + sql)) {
            for (int page = 0; page < pages; page++) {
                statement.setInt(1, page * 16);
                try (ResultSet result = statement.executeQuery()) {
                    assertThat(result.next()).isTrue();
                    Matcher matcher = STEPS.matcher(result.getString(1));
                    assertThat(matcher.find()).isTrue();
                    steps += Long.parseLong(matcher.group(1));
                }
            }
        }
        return steps;
    }
}
