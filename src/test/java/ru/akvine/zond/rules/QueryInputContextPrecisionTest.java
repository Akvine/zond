package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.UnknownFieldInQueryRule;
import ru.akvine.zond.rules.performance.FunctionOnColumnInWhereRule;
import ru.akvine.zond.rules.security.SqlConcatenationRule;
import ru.akvine.zond.rules.support.SqlSources;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class QueryInputContextPrecisionTest {
    @TempDir
    public Path directory;

    public List<Integer> input(String body) {
        return RuleTests.lines(new SqlConcatenationRule(), """
                @RestController class Report {
                    JdbcTemplate jdbc;
                    static final Map<String,String> SORT = Map.of("name", "last_name", "time", "created_at");
                    @GetMapping("/list")
                    public void read(@RequestParam String sort, @RequestParam String field) {
                """ + body + " } }");
    }

    @Test
    public void fixedMapValuesConstrainTheResultEvenWhenKeysComeFromTheRequest() {
        assertThat(input("""
                String name = SORT.getOrDefault(sort, "id");
                jdbc.queryForList("select id from users order by " + name);
                jdbc.queryForList("select id from users order by %s".formatted(SORT.get(sort)));
                jdbc.queryForList("select id from users order by " + Map.ofEntries(Map.entry("key","id")).get(sort));
                """)).isEmpty();
    }

    @Test
    public void dynamicFallbackMutableMappingsAndExternalValuesStillReachSql() {
        assertThat(input("""
                jdbc.queryForList("select id from users order by " + SORT.getOrDefault(sort, field));
                jdbc.queryForList("select id from users order by %s".formatted(Map.of("key",field).get(sort)));
                Map<String,String> mutable = new HashMap<>(SORT);
                mutable.put("key", field);
                jdbc.queryForList("select id from users order by " + mutable.get(sort));
                """)).containsExactlyInAnyOrder(6, 7, 10);
    }

    @Test
    public void distinguishesAllowlistMembershipFromSubstringAndValidationOfAnotherName() {
        assertThat(input("""
                if (Set.of("id","name").contains(sort)) {
                    jdbc.queryForList("select id from users order by " + sort);
                    jdbc.queryForList("select id from users order by " + field);
                }
                if (field.contains("name")) {
                    jdbc.queryForList("select id from users order by " + field);
                }
                if ("id,name".contains(sort)) {
                    jdbc.queryForList("select id from users order by " + sort);
                }
                """)).containsExactlyInAnyOrder(8, 11, 14);
    }

    @Test
    public void constantSwitchSelectionAndBoundValuesAreDistinctFromDirectConcatenation() {
        assertThat(input("""
                String column = switch (sort) { case "name" -> "last_name"; default -> "id"; };
                jdbc.queryForList("select id from users order by " + column);
                jdbc.queryForList("select id from users where name=?", sort);
                jdbc.queryForList("select id from users order by " + sort);
                """)).containsExactly(9);
    }

    @Test
    public void jmixUsesJpqlEntityMappingForDerivedPathsAndSharedQueries() {
        String source = """
                @Entity @Table(name="plans") class Plan { @OneToMany List<Detail> fields; }
                @Entity @Table(name="attributes") class Detail { @Column(name="value_type") String rawType; }
                class Reports {
                    UnconstrainedDataManager raw;
                    DataManager data;
                    OtherService other;
                    public void read() {
                        String base = "select distinct d.rawType from Plan p join p.fields d ";
                        raw.loadValue(base + "where lower(d.rawType) = lower(:type)", String.class);
                        data.load(Plan.class).query("select p from Plan p where p.absent = :id");
                        raw.loadValues("select p.absent from Plan p");
                        other.loadValues("select p.unknown from Plan p");
                    }
                }
                """;
        ScanContext context = new ProjectFixture(directory).source("Reports.java", source)
                .write("db/migration/V1__schema.sql", "create table attributes(value_type varchar(20));").context();
        assertThat(SqlSources.of(context)).hasSize(3).allMatch(query -> !query.nativeSql());
        assertThat(new UnknownFieldInQueryRule().checkProject(context.sources())).extracting(Violation::line)
                .containsExactlyInAnyOrder(10, 11);
        assertThat(new FunctionOnColumnInWhereRule().checkContext(context)).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("attributes.value_type");
            assertThat(issue.line()).isEqualTo(9);
        });
    }
}
