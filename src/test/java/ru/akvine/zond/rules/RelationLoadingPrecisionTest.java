package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.LazyRelationInMappingRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class RelationLoadingPrecisionTest {
    private static final String PROGRAM = """
            import java.util.*;
            import java.util.stream.*;
            import java.util.function.*;
            import jakarta.persistence.*;
            import org.hibernate.Hibernate;
            import org.springframework.data.jpa.repository.JpaRepository;
            import org.springframework.data.jpa.repository.Query;
            import org.springframework.data.jpa.repository.EntityGraph;
            @Entity class Account {
                @Id Long id;
                public Long getId() { return id; }
                public String getName() { return ""; }
            }
            @Entity class Entry {
                @Id Long id;
                @ManyToOne(fetch=FetchType.LAZY) Account owner;
                @ManyToOne(fetch=FetchType.LAZY) Account editor;
                public Account getOwner() { return owner; }
                public Account getEditor() { return editor; }
                public Long getId() { return id; }
            }
            interface Catalog extends JpaRepository<Entry,Long> {
                %s
                List<Entry> read(int limit);
            }
            class Report {
                public static void use(Object value) {}
                public static void run(Catalog catalog, EntityManager em) {
                    %s
                }
                %s
            }
            """;
    private static final String QUERY = "@Query(\"select e from Entry e where e.id <= :limit\")";
    private static final String FETCH = "@Query(\"select e from Entry e join fetch e.owner where e.id <= :limit\")";
    private static final String DTO = """
            public static class View {
                public View(Entry row) { use(row.getOwner().getName()); }
            }
            public static Object map(Entry row) { return row.getOwner().getName(); }
            """;

    public static List<Violation> check(String source, LazyRelationInMappingRule rule) {
        List<SourceFile> files = RuleTests.project(Map.of("Report.java", source));
        return rule.checkContext(new ScanContext(Path.of("."), files, List.of(), List.of()));
    }

    public static List<Violation> check(String query, String conversion, String extra) {
        return check(PROGRAM.formatted(query, conversion, extra), new LazyRelationInMappingRule());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for (Entry row : catalog.read(50)) { Account ref = row.getOwner(); use(ref.getName()); }",
            "for (Entry row : catalog.read(50)) { use((row.getOwner()).getName()); }",
            "List<Entry> rows = catalog.read(50); for (int i=0; i<rows.size(); i++) { use(rows.get(i).getOwner().getName()); }",
            "Iterator<Entry> it = catalog.read(50).iterator(); while (it.hasNext()) { Entry item = it.next(); use(item.getOwner().getName()); }",
            "for (Entry row : catalog.read(50)) { Hibernate.initialize(row.getOwner()); }",
            "for (Entry row : catalog.read(50)) { if (!Hibernate.isInitialized(row.getOwner())) { use(row.getOwner().getName()); } }",
            "use(catalog.read(50).stream().map(View::new).toList());",
            "use(catalog.read(50).stream().map(Report::map).toList());",
            "Function<Entry,Object> toDto = Report::map; use(catalog.read(50).stream().map(toDto).toList());",
            "use(catalog.read(50).stream().map(Entry::getOwner).map(Account::getName).toList());",
            "use(catalog.read(50).stream().map(row -> row.getOwner()).filter(Objects::nonNull).map(Account::getName).toList());",
            "use(catalog.read(50).stream().collect(Collectors.groupingBy(row -> row.getOwner().getName())));",
            "use(catalog.read(50).stream().sorted(Comparator.comparing(row -> row.getOwner().getName())).toList());",
            "use(catalog.read(50).stream().filter(row -> true).map(Report::map).count());",
            "use(catalog.read(50).stream().map(Report::map).filter(value -> false).findFirst());"
    })
    public void checksThePlanOfTheSpecificSource(String program) {
        assertThat(check(QUERY, program, DTO)).as(program).hasSize(1);
        assertThat(check(FETCH, program, DTO)).as(program).isEmpty();
        assertThat(check(FETCH.replace("e.owner", "e.editor"), program, DTO)).hasSize(1);
        assertThat(check("@EntityGraph(attributePaths = \"owner\")", program, DTO)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for (Entry row : catalog.read(50)) { use(row.getOwner().getId()); }",
            "for (Entry row : catalog.read(50)) { use(row.getOwner().getClass()); }",
            "for (Entry row : catalog.read(50)) { use(row.getOwner()!=null); }",
            "for (Entry row : catalog.read(50)) { use(em.getEntityManagerFactory().getPersistenceUnitUtil().getIdentifier(row.getOwner())); }",
            "for (Entry row : catalog.read(50)) { if (Hibernate.isInitialized(row.getOwner())) { use(row.getOwner().getName()); } }",
            "for (Entry row : catalog.read(50)) { if (!Hibernate.isInitialized(row.getOwner())) { continue; } use(row.getOwner().getName()); }",
            "for (Entry row : catalog.read(50)) { use(row.getOwner().getName()); break; }",
            "List<Entry> rows = catalog.read(50); for (Entry row : rows) { Entry first = rows.get(0); use(first.getOwner().getName()); }",
            "List<Entry> rows = catalog.read(50); Entry first=rows.get(0); for (Entry row : rows) { use(new View(first)); }",
            "catalog.read(50).stream().map(Report::map);",
            "use(catalog.read(50).stream().map(Entry::getOwner).map(Account::getId).toList());",
            "use(catalog.read(50).stream().map(row -> row.getOwner().getName()).count());",
            "use(catalog.read(50).stream().map(View::new).findFirst());",
            "use(catalog.read(50).stream().map(Entry::getOwner).limit(1).map(Account::getName).toList());"
    })
    public void skipsProxiesThatAreNotReadRepeatedly(String program) {
        assertThat(check(QUERY, program, DTO)).as(program).isEmpty();
    }

    @Test
    public void distinguishesOlderStreamImplementations() {
        String source = PROGRAM.formatted(QUERY, "use(catalog.read(50).stream().map(Report::map).count());", DTO);
        assertThat(check(source, new LazyRelationInMappingRule(8))).hasSize(1);
        assertThat(check(source, new LazyRelationInMappingRule(21))).isEmpty();
    }

    @Test
    public void followsTheRightArgumentThroughHelpersAndRecursion() {
        String code = """
                List<Entry> rows = catalog.read(50);
                Entry first = rows.get(0);
                for (Entry row : rows) { use(convert(first, row)); }
                """;
        String helpers = """
                public static Object convert(Entry fixed, Entry current) { return through(current); }
                public static Object through(Entry entry) { return copy(entry); }
                public static Object copy(Entry entry) { Entry item = entry; return format(item); }
                public static Object format(Entry item) { return item.getOwner().getName(); }
                """;
        assertThat(check(QUERY, code, helpers)).hasSize(1);
        assertThat(check(QUERY, code, helpers.replace("through(current)", "through(fixed)"))).isEmpty();
        assertThat(check(QUERY, code, helpers.replace("return item.getOwner().getName();", "return through(item);")))
                .isEmpty();
    }

    @Test
    public void distinguishesDelayedOrGuardedReadingAndUsingOnlyTheIdentifier() {
        String code = "use(catalog.read(50).stream().map(Report::map).toList());";
        String helper = """
                public static Object map(Entry row) { return convert(row.getOwner()); }
                public static Object convert(Account ref) { return ref.getName(); }
                """;
        assertThat(check(QUERY, code, helper)).hasSize(1);
        assertThat(check(QUERY, code, helper.replace("ref.getName()", "ref.getId()"))).isEmpty();
        assertThat(check(QUERY, code, helper.replace("ref.getName()", "ref != null"))).isEmpty();
        assertThat(check(QUERY, code, DTO.replace("return row.getOwner()", "return (Supplier<String>) () -> row.getOwner()")))
                .isEmpty();
    }

    @Test
    public void checksAllReadsInTheSelectedConstructorAndReportsPathsOnDemand() {
        String code = "use(catalog.read(50).stream().map(View::new).toList());";
        String constructors = """
                public static class View {
                    public View(Entry row) {
                        use(row.getOwner().getName());
                        use(row.getEditor().getName());
                    }
                    public View(Entry row, int mode) { use(row.getOwner().getName()); }
                }
                """;
        LazyRelationInMappingRule rule = new LazyRelationInMappingRule();
        assertThat(check(PROGRAM.formatted(QUERY, code, constructors), rule)).singleElement().satisfies(finding -> {
            assertThat(finding.message()).contains("Entry.owner", "Entry.editor");
            assertThat(finding.steps()).isEmpty();
        });
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(check(PROGRAM.formatted(FETCH, code, constructors), rule)).singleElement().satisfies(finding -> {
            assertThat(finding.message()).contains("Entry.editor").doesNotContain("Entry.owner");
            assertThat(finding.steps()).hasSize(3);
            assertThat(finding.steps().getLast().action()).contains("editor");
        });
        assertThat(check(QUERY, code, constructors.replace("row.getOwner().getName()", "row.getId()")
                .replace("row.getEditor().getName()", "row.getId()"))).isEmpty();
    }
}
