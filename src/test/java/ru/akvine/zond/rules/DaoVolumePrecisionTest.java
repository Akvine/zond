package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.InMemoryAggregateRule;
import ru.akvine.zond.rules.performance.InMemoryFilteringRule;
import ru.akvine.zond.rules.performance.InMemoryLimitAfterQueryRule;
import ru.akvine.zond.rules.performance.ListLoadedForCountRule;
import ru.akvine.zond.rules.performance.UnboundedDaoResultRule;
import ru.akvine.zond.rules.support.QueryWindow;
import ru.akvine.zond.rules.support.SelectionVolume;
import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.services.FindingFilters;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class DaoVolumePrecisionTest {
    private static final String SCHEMA = """
            create table items(id bigint primary key, price bigint, label varchar(32));
            create table sales(id bigint primary key, item_id bigint not null, ref bigint unique);
            create table stock(location_id bigint, item_id bigint, primary key(location_id, item_id));
            """;
    private final ListLoadedForCountRule count = new ListLoadedForCountRule();
    private final InMemoryFilteringRule filter = new InMemoryFilteringRule();
    private final InMemoryLimitAfterQueryRule cut = new InMemoryLimitAfterQueryRule();
    private final InMemoryAggregateRule aggregate = new InMemoryAggregateRule();
    private final UnboundedDaoResultRule read = new UnboundedDaoResultRule();

    @ParameterizedTest
    @ValueSource(strings = {
            "select id from items where label='limit 1'",
            "select id from items order by id limit 2",
            "select id from items order by id offset 3 rows",
            "select top 4 id from items",
            "select top 25 percent id from items order by id",
            "select price from items order by price fetch first 3 rows with ties",
            "select id from items order by id fetch first 25 percent rows only",
            "select id from items where rownum() < 5",
            "select id from (select id from items order by id limit 3) subset",
            "with recent as (select id from items limit 3) select id from recent",
            "select id from items where price in (select price from items limit 3)",
            "select coalesce(sum(price),0) from items",
            "select max(id) over () from items",
            "select count(*) from items group by id",
            "select id from items where id=1",
            "select id from items where 1=id and price>=0",
            "select id from items where id in (1, 2, 3)",
            "select id from items where id=1 or price=1",
            "select id from items where id=id",
            "select id from sales where ref=1",
            "select id from sales where ref is null",
            "select item_id from stock where location_id=1",
            "select item_id from stock where location_id=1 and item_id=2",
            "select item_id from stock where (location_id=1 and item_id=2) or (location_id=1 and item_id=3)",
            "select s.id from sales s left join items p on s.item_id=p.id where s.id=2",
            "select p.id from items p join sales s on s.item_id=p.id where p.id=1",
            "select p.id from items p join sales s on s.id=p.id or s.item_id=p.id where p.id=1",
            "select p.id from items p join items x on x.id=p.id where p.id=x.id",
            "select p.id from items p join items x on x.id=p.id where p.id=1",
            "select id from items where id=1 union all select id from sales"
    })
    public void verifiesRealResultCardinalityWithH2(String sql) throws SQLException {
        int small = rows(sql, 32);
        int large = rows(sql, 128);
        String code = """
                import org.springframework.jdbc.core.JdbcTemplate;
                class Lookup {
                    public int amount(JdbcTemplate jdbc) {
                        return jdbc.queryForList("%s", Long.class).size();
                    }
                }
                """.formatted(sql);
        assertThat(count.checkContext(context(code, SCHEMA))).as("%s (%d, %d)", sql, small, large)
                .hasSize(large > 2 * Math.max(1, small) ? 1 : 0);
    }

    public int rows(String sql, int count) throws SQLException {
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:")) {
            JdbcTemplate jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            SCHEMA.lines().forEach(jdbc::execute);
            jdbc.update("insert into items select x, mod(x,2), 'limit 1' from system_range(1,?)", count);
            jdbc.update("insert into sales select x, 1, case when mod(x,2)=1 then x else null end"
                    + " from system_range(1,?)", count);
            jdbc.update("insert into stock select 1, x from system_range(1,?)", count);
            return jdbc.queryForList(sql, Long.class).size();
        }
    }

    public ScanContext context(String code, String schema) {
        SourceFile source = RuleTests.parse(Path.of("src/main/java/Lookup.java"), code);
        TextFile migration = new TextFile(Path.of("src/main/resources/schema.sql"), schema.lines().toList(), TextFileType.SQL);
        return new ScanContext(Path.of("."), List.of(source), List.of(), List.of(migration));
    }

    @Test
    public void fullReadRequiresMaterializationAndNoActualRestriction() {
        String code = """
                class Load {
                    public void fetch(JdbcTemplate jdbc, DataManager db, EntityManager em) {
                        jdbc.queryForList("select id from items", Long.class);
                        jdbc.queryForList("select id from items where active=true", Long.class);
                        jdbc.queryForObject("select count(*) from items", Long.class);
                        jdbc.queryForStream("select * from items", mapper);
                        jdbc.query("select * from items", result -> result.next());
                        db.load(Item.class).all().list();
                        db.load(Item.class).all().maxResults(2).list();
                        db.load(Item.class).condition(byStatus).list();
                        em.createQuery("select i from Item i", Item.class).getResultList();
                        em.createQuery("select i from Item i", Item.class).getResultStream();
                    }
                }
                """;
        assertThat(RuleTests.lines(read, code)).containsExactly(3, 8, 11);
    }

    @Test
    public void jdbcSettingsApplyToTheRightReceiverBeforeTheRead() {
        String code = """
                class Load {
                    public void fetch(JdbcTemplate first, JdbcTemplate second) {
                        JdbcTemplate alias = first;
                        first.setFetchSize(20);
                        first.queryForList("select id from items").size();
                        alias.setMaxRows(7);
                        first.queryForList("select id from items").size();
                        second.queryForList("select id from items").size();
                        first.setMaxRows(0);
                        first.queryForList("select id from items").size();
                    }
                }
                """;
        assertThat(RuleTests.lines(count, code)).containsExactly(5, 8, 10);
    }

    @Test
    public void firstResultIsAnOffsetAndAnUnrelatedSetterDoesNotRestrictTheQuery() {
        String code = """
                class Load {
                    public void fetch(EntityManager em, Session session) {
                        TypedQuery<Item> original = em.createQuery("select i from Item i", Item.class);
                        TypedQuery<Item> other = em.createQuery("select i from Item i", Item.class);
                        TypedQuery<Item> alias = original;
                        alias.setFirstResult(10);
                        other.setMaxResults(4);
                        original.getResultList().getFirst();
                        alias.setMaxResults(2);
                        original.getResultList().getFirst();
                        session.createQuery("select i from Item i", Item.class).setFetchSize(4).list().get(0);
                        session.createQuery("select i from Item i", Item.class).setMaxResults(4).list().get(0);
                    }
                }
                """;
        assertThat(RuleTests.lines(cut, code)).containsExactly(8, 11);
    }

    @Test
    public void differentQueryVariantsAndDistinctSchemasNeverShareAPositiveProof() {
        String code = """
                class Load {
                    public boolean read(NamedParameterJdbcTemplate jdbc, boolean latest) {
                        String sql = "select id from items where id=:id" + (latest ? " limit 2" : "");
                        return jdbc.queryForList(sql, args, Long.class).isEmpty();
                    }
                }
                """;
        ScanContext bounded = context(code, SCHEMA);
        assertThat(count.checkContext(bounded)).isEmpty();
        ScanContext noKey = context(code, SCHEMA.replace("id bigint primary key, price", "id bigint, price"));
        assertThat(count.checkContext(noKey)).extracting(Violation::confidenceOrDefault)
                .containsExactly(Confidence.SUSPICION);
        assertThat(count.checkContext(bounded)).isEmpty();
    }

    @Test
    public void applicationMappersAreNotColumnsButPropertyProjectionsKeepLineage() {
        String code = """
                class Load {
                    public void fetch(DataManager db, ItemRepository items) {
                        items.findAll().stream().map(item -> registry.lookup(item.getCode())).filter(Objects::nonNull).toList();
                        items.findAll().stream().map(Converter::fromId).filter(x -> x != null).toList();
                        db.load(Item.class).all().list().stream().filter(Objects::nonNull).toList();
                        items.findAll().stream().map(Item::getName).filter(Objects::nonNull).toList();
                        items.findAll().stream().mapToLong(x -> x.getPrice()).sum();
                        db.load(Item.class).all().list().stream().map(x -> (Item) x).max(Comparator.comparing(Item::getId));
                    }
                }
                """;
        assertThat(RuleTests.lines(filter, code)).containsExactly(6);
        assertThat(RuleTests.lines(aggregate, code)).containsExactly(7, 8);
    }

    @Test
    public void customLibrariesAndUnrelatedKeysCannotSuppressOrCreateWarnings() {
        String code = """
                import application.api.JdbcTemplate;
                import com.example.DataManager;
                class Load {
                    public void fetch(JdbcTemplate jdbc, DataManager db) {
                        jdbc.queryForList("select id from items").size();
                        db.load(Item.class).all().list().size();
                    }
                }
                """;
        assertThat(RuleTests.lines(count, code)).isEmpty();
        assertThat(RuleTests.lines(read, code)).isEmpty();
        assertThat(SelectionVolume.sql(SqlTokens.parse(
                "select t.id from (select id from items limit 1) t join sales s on s.item_id=t.id")))
                .isNotEqualTo(QueryWindow.RESTRICTED);
        assertThat(SelectionVolume.sql(SqlTokens.parse(
                "select (select max(price) from items) from sales"))).isNotEqualTo(QueryWindow.RESTRICTED);
    }

    @Test
    public void preservesAPathAcrossAnAdapterWithoutReportingTheSameReadTwice() {
        String code = """
                import java.util.*;
                interface Orders { public List<Long> findByStatus(); }
                @Repository class Stored implements Orders {
                    public JdbcTemplate jdbc;
                    public List<Long> findByStatus() { return fetch(); }
                    public List<Long> fetch() {
                        return jdbc.queryForList("select id from items", Long.class);
                    }
                }
                class View {
                    public int size(Orders orders) {
                        List<Long> saved = orders.findByStatus();
                        return saved.size();
                    }
                }
                """;
        ScanContext context = context(code, SCHEMA);
        List<Violation> plain = count.checkContext(context);
        assertThat(plain).extracting(Violation::line).containsExactly(12);
        assertThat(plain.getFirst().steps()).isEmpty();
        count.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        List<Violation> warnings = new ArrayList<>(count.checkContext(context));
        assertThat(warnings.getFirst().steps()).extracting(Violation.Step::line).containsExactly(7, 12, 13);
        assertThat(warnings.getFirst().reportMessage()).doesNotContain("select id");
        warnings.addAll(read.check(context.sources().getFirst()));
        assertThat(warnings).hasSize(2);
        FindingFilters.mergeQueryWork(warnings);
        assertThat(warnings).extracting(Violation::ruleCode).containsExactly(count.code());
    }

    @Test
    public void limitsAndKnownUniqueKeysSurviveWrappers() {
        String code = """
                import java.util.*;
                @Repository class OrderRepository {
                    public JdbcTemplate jdbc;
                    public List<Long> findRecent() {
                        return jdbc.queryForList("select id from items limit 3", Long.class);
                    }
                    public List<Long> findByCode(long code) {
                        return jdbc.queryForList("select id from items where id=?", Long.class, code);
                    }
                    public List<Long> findCount() {
                        return jdbc.queryForList("select count(*) from items", Long.class);
                    }
                    public List<Long> findDrafts() {
                        return jdbc.queryForList("select id from items where price=0", Long.class);
                    }
                }
                class View {
                    public void print(OrderRepository orders) {
                        orders.findRecent().size();
                        orders.findByCode(4).size();
                        orders.findCount().size();
                        orders.findDrafts().size();
                    }
                }
                """;
        assertThat(count.checkContext(context(code, SCHEMA))).extracting(Violation::line).containsExactly(22);
    }

    @Test
    public void everyFeasibleVariantCanHaveItsOwnProofOfSmallSize() {
        String code = """
                class View {
                    public void print(JdbcTemplate jdbc, boolean latest) {
                        StringBuilder query = new StringBuilder("select id from items ");
                        if (latest) {
                            query.append("limit 3");
                        } else {
                            query.append("where id=1");
                        }
                        jdbc.queryForList(query.toString()).size();
                        String filter = latest ? "limit 3" : "where price=1";
                        jdbc.queryForList("select id from items " + filter).size();
                    }
                }
                """;
        assertThat(count.checkContext(context(code, SCHEMA))).extracting(Violation::line).containsExactly(11);
    }

    @Test
    public void bulkIndexAndRepeatedRebuildHaveDifferentCosts() {
        String code = """
                import java.util.*;
                import java.util.stream.*;
                class View {
                    public void print(DataManager dataManager, List<Group> groups) {
                        Map<Long, Item> index = dataManager.load(Item.class).all().list().stream()
                                .collect(Collectors.toMap(Item::getId, x -> x));
                        for (Group group : groups) {
                            Map<Long, Item> active = dataManager.load(Item.class).all().list().stream()
                                    .collect(Collectors.toMap(Item::getId, x -> x));
                            update(group, active);
                        }
                    }
                }
                """;
        assertThat(RuleTests.check(read, code)).extracting(Violation::confidenceOrDefault)
                .containsExactly(Confidence.SUSPICION, Confidence.PROBABLE);
    }

    @Test
    public void zeroMaxRowsFollowsTheJdbcVersionOfTheApplication() throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:zeroMaxRows")) {
            JdbcTemplate jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            String query = "select x from system_range(1,42)";
            jdbc.setMaxRows(5);
            assertThat(jdbc.queryForList(query)).hasSize(5);
            jdbc.setMaxRows(0);
            assertThat(jdbc.queryForList(query)).isEmpty();
            jdbc.setMaxRows(-1);
            assertThat(jdbc.queryForList(query)).hasSize(42);
        }
        String code = """
                class Stats {
                    public void fetch(JdbcTemplate jdbc, boolean clear) {
                        jdbc.setMaxRows(0);
                        jdbc.queryForList("select id from orders").size();
                        if (clear) { jdbc.setMaxRows(-1); }
                        jdbc.queryForList("select id from orders").size();
                    }
                }
                """;
        for (String release : List.of("5.3.30", "6.1.13", "6.2.5", "7.0.9")) {
            TextFile build = new TextFile(Path.of("build.gradle"), List.of("dependencies {",
                    "    implementation 'org.springframework:spring-jdbc:" + release + "'", "}"), TextFileType.GRADLE);
            SourceFile source = RuleTests.parse(Path.of("src/main/java/Stats.java"), code);
            ScanContext context = new ScanContext(Path.of("."), List.of(source), List.of(), List.of(build));
            List<Integer> lines = release.startsWith("7") ? List.of(6) : List.of(4, 6);
            assertThat(count.checkContext(context)).as(release).extracting(Violation::line).isEqualTo(lines);
            assertThat(new UnboundedDaoResultRule().checkContext(context)).as(release).extracting(Violation::line)
                    .isEqualTo(lines);
        }
    }
}
