package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.LazyRelationInMappingRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.RelationPlanPrecisionTest.scan;

public class RelationGraphPrecisionTest {
    private static final String QUERY = "select e from Entry e";
    private static final String JOIN = QUERY + " left join fetch e.owner o";
    private static final String LOOP = "for (Entry row : catalog.list()) { use(row.getOwner().getName()); }";
    private static final String NESTED = "use(catalog.list().stream().map(View::new).toList());";
    private static final String HELPERS = """
            public class View {
                public View(Entry row) { new Nested(row.getOwner()); }
            }
            public class Nested {
                public Nested(Owner o) { total(o); }
            }
            public class IdOnly {
                public IdOnly(Owner o) { o.getKey(); }
            }
            public static int total(Owner target) { return target.getRecords().size(); }
            public static String getIdentifier(Owner value) { return value.getName(); }
            """;

    @TempDir
    Path root;

    public static String source(String query, String operation) {
        return "import org.hibernate.Hibernate;\n" + RelationPlanPrecisionTest.program("e.id>0")
                .replace(QUERY + " where e.id>0", query)
                .replace(LOOP, operation)
                .replace("class Report {", "class Report {\n" + HELPERS)
                .replace("class Owner {\n    @Id Long id;", """
                        class Owner {
                            @Id Long key;
                            public Long getKey() { return key; }
                            public String getId() { return code; }""");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for (Entry e : catalog.list()) { use(e.getOwner().getRecords().size()); }",
            "for (Entry e : catalog.list()) { Owner o = e.getOwner(); use(o.getRecords().size()); }",
            "for (Entry e : catalog.list()) { use(total(e.getOwner())); }",
            "use(catalog.list().stream().map(Entry::getOwner).map(Report::total).toList());",
            "use(catalog.list().stream().map(e -> e.getOwner()).map(Owner::getRecords).map(List::size).toList());",
            NESTED
    })
    public void verifiesTheWholePathThroughScopesAndAliases(String operation) {
        String child = " join fetch o.records";
        assertThat(scan(source(JOIN, operation))).singleElement().satisfies(finding ->
                assertThat(finding.message()).contains("Owner.records").doesNotContain("Entry.owner"));
        assertThat(scan(source(JOIN + child, operation))).isEmpty();
        assertThat(scan(source(JOIN + " where o.key = :key", operation))).isEmpty();
        assertThat(scan(source(JOIN + " where e.owner.key = :key", operation))).isEmpty();
        assertThat(scan(source(JOIN + " where o.domain = :key", operation))).hasSize(1);
        assertThat(scan(source(JOIN + " where o.key = :a or o.key = :b", operation))).hasSize(1);
    }

    @Test
    public void inversePathInGraphStillNeedsVerificationButExplicitJoinDoesNot() {
        String graph = """
                @NamedEntityGraph(name="full",
                    attributeNodes=@NamedAttributeNode(value="owner",subgraph="details"),
                    subgraphs=@NamedSubgraph(name="details",attributeNodes=@NamedAttributeNode("records")))
                """;
        String code = source(QUERY, NESTED).replace("@Entity class Entry", graph + "@Entity class Entry")
                .replace("@Query(", "@org.springframework.data.jpa.repository.EntityGraph(\"full\") @Query(");
        assertThat(scan(code)).singleElement().satisfies(finding -> {
            assertThat(finding.message()).contains("Owner.records", "mappedBy").doesNotContain("Entry.owner");
            assertThat(finding.confidenceOrDefault()).isEqualTo(Confidence.SUSPICION);
        });
        assertThat(scan(code.replace("mappedBy=\"owner\"", "mappedBy=\"editor\""))).isEmpty();
        assertThat(scan(code.replace(QUERY, JOIN + " left join fetch o.records"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for (Entry row : catalog.list()) { use(row.getOwner().getKey()); }",
            "for (Entry row : catalog.list()) { use(new IdOnly(row.getOwner())); }",
            "use(catalog.list().stream().map(Entry::getOwner).map(Owner::getKey).toList());",
            "use(catalog.list().stream().map(row -> row.getOwner()).map(owner -> owner.getKey()).toList());"
    })
    public void usesTheActualIdentifierAndTheProxyComplianceSetting(String operation) {
        String code = source(QUERY, operation);
        assertThat(scan(code)).isEmpty();
        assertThat(scan(code.replace(".getKey()", ".getId()").replace("::getKey", "::getId")))
                .hasSize(1);
        assertThat(new ProjectFixture(root).source("Report.java", code)
                .write("src/main/resources/application.properties", "spring.jpa.properties.hibernate.jpa.compliance.proxy=true")
                .check(new LazyRelationInMappingRule())).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "if (Hibernate.isInitialized(proxy)) { use(proxy.getName()); }",
            "if (!Hibernate.isInitialized(proxy)) { continue; } use(proxy.getName());",
            "use(!Hibernate.isInitialized(proxy) || proxy.getName() != null);",
            "use(Hibernate.isInitialized(row.getOwner()) ? row.getOwner().getName() : null);",
            "if (util.isLoaded(row, \"owner\")) { use(row.getOwner().getName()); }",
            "if (util.isLoaded(proxy)) { use(proxy.getName()); }",
            "use(System.identityHashCode(proxy));", "use(proxy.hashCode());", "use(proxy.getClass());"
    })
    public void understandsGuardsAndIdentityOperations(String operation) {
        String input = "PersistenceUnitUtil util=em.getEntityManagerFactory().getPersistenceUnitUtil();"
                + " for (Entry row:catalog.list()) { Owner proxy=row.getOwner(); " + operation + " }";
        assertThat(scan(source(QUERY, input))).isEmpty();
    }

    @Test
    public void checksTheCalleeAndIdentitySemantics() {
        assertThat(scan(source(QUERY, LOOP.replace("row.getOwner().getName()", "getIdentifier(row.getOwner())"))))
                .hasSize(1);
        String code = source(QUERY, LOOP.replace("getName()", "hashCode()"));
        assertThat(scan(code)).isEmpty();
        assertThat(scan(code.replace("class Owner", "@Data class Owner"))).hasSize(1);
        assertThat(scan(code.replace("class Owner {", "class Owner { public boolean equals(Object o){ return true; }")))
                .hasSize(1);
        String branch = LOOP.replace("use(", "if (Hibernate.isInitialized(row.getEditor())) { use(") + " }";
        assertThat(scan(source(QUERY, branch))).extracting(Violation::confidenceOrDefault)
                .containsExactly(Confidence.SUSPICION);
        assertThat(scan(source(QUERY + " join fetch e.editor", branch))).extracting(Violation::confidenceOrDefault)
                .containsExactly(Confidence.PROBABLE);
    }

    @Test
    public void localLookupFromPreloadedRowsDoesNotIntroduceAProxyAfterPersist() {
        String code = """
                import java.util.*;
                @Entity class Owner { @Id Long id; public String getName() { return ""; } }
                @Entity class Entry {
                    @Id @GeneratedValue Long id;
                    @ManyToOne(fetch=FetchType.LAZY) Owner owner;
                }
                interface Entries extends JpaRepository<Entry, Long> {}
                interface Owners extends JpaRepository<Owner, Long> {}
                class View { public View(Entry row) { use(row.getOwner().getName()); } }
                class Store {
                    Entries entries;
                    Owners owners;
                    public void create(List<String> labels) {
                        List<Owner> existing = owners.findAll();
                        for (String label : labels) {
                            Entry row = new Entry();
                            row.setOwner(choose(label, existing));
                            Entry result = entries.save(row);
                            use(new View(result));
                        }
                    }
                    public Owner choose(String label, List<Owner> values) {
                        for (Owner current : values) {
                            if (current.getName().equals(label)) { return current; }
                        }
                        throw new IllegalArgumentException();
                    }
                }
                """;
        assertThat(scan(code)).isEmpty();
        assertThat(scan(code.replace("entries.save(", "entries.saveAndFlush("))).isEmpty();
        assertThat(scan(code.replace("choose(label, existing)", "existing.stream().findFirst().orElseThrow()"))).isEmpty();
        assertThat(scan(code.replace("return current;", "return em.getReference(Owner.class, id);"))).hasSize(1);
        assertThat(scan(code.replace("row.setOwner", "existing.add(proxy); row.setOwner"))).hasSize(1);
        assertThat(scan(code.replace("for (Owner current", "values.add(proxy); for (Owner current"))).hasSize(1);
        assertThat(scan(code.replace("Entry row = new Entry();", "Entry row = new Entry().setId(3L);"))).hasSize(1);
    }
}
