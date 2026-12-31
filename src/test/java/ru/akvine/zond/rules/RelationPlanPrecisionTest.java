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

public class RelationPlanPrecisionTest {
    private static final String MODEL = """
            import java.util.*;
            import jakarta.persistence.*;
            import org.hibernate.annotations.BatchSize;
            import org.springframework.data.jpa.repository.JpaRepository;
            import org.springframework.data.jpa.repository.Query;
            @Entity @Table(name="owners") class Owner {
                @Id Long id;
                @Column(name="business_code") String code;
                @Column(name="tenant") int domain;
                @OneToMany(mappedBy="owner") List<Entry> records;
                public String getName() { return ""; }
                public List<Entry> getRecords() { return records; }
            }
            @NamedEntityGraph(name="withOwner", attributeNodes=@NamedAttributeNode("owner"))
            @Entity class Entry {
                @Id Long id;
                @ManyToOne(fetch=FetchType.LAZY) Owner owner;
                @ManyToOne(fetch=FetchType.LAZY) Owner editor;
                public Owner getOwner() { return owner; }
                public Owner getEditor() { return editor; }
            }
            interface Catalog extends JpaRepository<Entry, Long> {
                %s
            }
            class Report {
                public static void use(Object value) {}
                public static void generate(Catalog catalog, EntityManager em) {
                    %s
                }
            }
            """;
    private static final String LOOP = "for (Entry row : catalog.list()) { use(row.getOwner().getName()); }";
    private static final String QUERY = "@Query(\"select e from Entry e where %s\") List<Entry> list();";
    private static final String HINT = "query.setHint(\"jakarta.persistence.fetchgraph\", graph);";
    private static final String GRAPH = """
            String jpql = "select e from Entry e";
            TypedQuery<Entry> query = em.createQuery(jpql, Entry.class);
            EntityGraph<Entry> graph = em.createEntityGraph(Entry.class);
            EntityGraph<Entry> alias = graph;
            %s
            List<Entry> rows = query.getResultList();
            %s
            for (Entry row : rows) { use(row.getOwner().getName()); }
            """;

    @TempDir
    Path root;

    public static List<Violation> scan(String source) {
        return RelationLoadingPrecisionTest.check(source, new LazyRelationInMappingRule());
    }

    public static String program(String predicate) {
        return MODEL.formatted(QUERY.formatted(predicate), LOOP);
    }

    @ParameterizedTest
    @ValueSource(strings = {"e.owner is null", "e.owner = :account", "e.owner.id in (2)", ":key = e.owner.id",
            "(e.owner.id = 1 or e.editor.id = 2) and e.owner.id = 4", "e.id=3",
            "(e.owner.id = 1 and e.id < 8) or (e.owner.id = 1 and e.id > 15)"})
    public void aSharedOrAbsentReferenceDoesNotGrowWithTheRowCount(String predicate) {
        assertThat(scan(program(predicate))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"e.editor is null", "e.owner is not null", "e.owner.id in (:ids)", "e.owner.id in (2,3)",
            "e.owner.id between 1 and 20", "e.owner.id = 1 or e.editor is null", "e.owner.id = e.id + 1",
            "e.owner.id = :low or e.owner.id = :high", "exists (select 1 from Entry f where f.owner.id = 1)"})
    public void selectionOfManyDistinctReferencesKeepsTheWarning(String predicate) {
        assertThat(scan(program(predicate))).hasSize(1);
    }

    @Test
    public void aNonUniqueRestrictionIsOnlyAClue() {
        String source = program("e.owner.code=:code");
        assertThat(scan(source)).extracting(Violation::confidenceOrDefault).containsExactly(Confidence.SUSPICION);
        assertThat(scan(source.replace("name=\"business_code\"", "name=\"business_code\",unique=true"))).isEmpty();
        assertThat(scan(source.replace("name=\"tenant\"", "name=\"tenant\", unique=true"))).hasSize(1);
        assertThat(scan(source.replace("e.owner.code=:code", "e.owner.code is null")
                .replace("name=\"business_code\"", "name=\"business_code\",unique=true"))).hasSize(1);
    }

    public List<Violation> withIndex(String predicate, String index) {
        return new ProjectFixture(root)
                .source("Report.java", program(predicate))
                .write("src/main/resources/db/migration/V1__schema.sql",
                        "create table owners(id bigint primary key, business_code varchar(64), tenant int);\n" + index)
                .check(new LazyRelationInMappingRule());
    }

    @Test
    public void requiresTheWholeUnconditionalUniqueKeyFromMigrations() {
        String one = "e.owner.code = :key";
        String both = one + " and e.owner.domain = :tenant";
        String single = "create unique index ix on owners(business_code)";
        String compound = "create unique index ix on owners(business_code, tenant);";
        assertThat(withIndex(one, single + ";")).isEmpty();
        assertThat(withIndex(one, single + " where tenant > 0;")).hasSize(1);
        assertThat(withIndex(one, single.replace("unique ", "") + ";")).hasSize(1);
        assertThat(withIndex(one, compound)).hasSize(1);
        assertThat(withIndex(both, compound)).isEmpty();
    }

    @Test
    public void readsTheRightOverloadAndPreservesThePlanSharedByAllCandidates() {
        String repo = """
                @Query("select e from Entry e join fetch e.owner") List<Entry> list(String order);
                @Query("select e from Entry e join fetch e.editor") List<Entry> list(Integer id);
                """;
        String iteration = LOOP.replace("catalog.list()", "catalog.list(key)");
        assertThat(scan(MODEL.formatted(repo, "String key = sort(); " + iteration))).isEmpty();
        assertThat(scan(MODEL.formatted(repo, "Integer key = id(); " + iteration))).hasSize(1);
        assertThat(scan(MODEL.formatted(repo.replace("e.owner", "e.editor"), iteration))).hasSize(1);
        assertThat(scan(MODEL.formatted(repo.replace("e.editor", "e.owner"), iteration))).isEmpty();
    }

    @Test
    public void usesTheGraphOfThisExecutionIncludingChangesByAlias() {
        String add = "alias.addAttributeNodes(\"owner\");";
        String named = HINT.replace(", graph", ", em.getEntityGraph(\"withOwner\")");
        String unrelated = HINT.replace(", graph", ", em.createEntityGraph(Entry.class)");
        assertThat(scan(MODEL.formatted("", GRAPH.formatted(add + HINT, "")))).isEmpty();
        assertThat(scan(MODEL.formatted("", GRAPH.formatted(HINT + add, "")))).isEmpty();
        assertThat(scan(MODEL.formatted("", GRAPH.formatted(HINT, add)))).hasSize(1);
        assertThat(scan(MODEL.formatted("", GRAPH.formatted(add, HINT)))).hasSize(1);
        assertThat(scan(MODEL.formatted("", GRAPH.formatted(unrelated + named, "")))).isEmpty();
        assertThat(scan(MODEL.formatted("", GRAPH.formatted(named + unrelated, "")))).hasSize(1);
        String second = "List<Entry> next = query.getResultList();";
        String both = GRAPH.formatted(add + HINT, unrelated + second) + LOOP.replace("catalog.list()", "next");
        assertThat(scan(MODEL.formatted("", both))).hasSize(1);
    }

    public List<Violation> withBatch(String source, int size) {
        return new ProjectFixture(root).source("Report.java", source)
                .write("src/main/resources/application.properties",
                        "spring.jpa.properties.hibernate.default_batch_fetch_size=" + size)
                .check(new LazyRelationInMappingRule());
    }

    @Test
    public void entityAndCollectionCanOverrideGlobalBatchingInBothDirections() {
        String source = program("e.id > 0");
        String entity = source.replace("class Owner", "@BatchSize(size=1) class Owner");
        assertThat(withBatch(source, 16)).isEmpty();
        assertThat(withBatch(entity, 16)).hasSize(1);
        assertThat(withBatch(entity.replace("size=1", "size=8"), 1)).isEmpty();
        String collection = MODEL.formatted("", "for (Owner o : owners) { use(o.getRecords().size()); }")
                .replace("EntityManager em", "List<Owner> owners, EntityManager em")
                .replace("@OneToMany", "@BatchSize(size=1) @OneToMany");
        assertThat(withBatch(collection, 16)).hasSize(1);
        assertThat(withBatch(collection.replace("size=1", "size=8"), 1)).isEmpty();
    }

    @Test
    public void propertyMappingsUseFetchModeAndIgnoreNamesOfOtherAnnotationAttributes() {
        String source = program("e.id > 0").replace("@ManyToOne(fetch=FetchType.LAZY) Owner owner;", "Owner owner;")
                .replace("public Owner getOwner()", "@ManyToOne(fetch=FetchType.LAZY) public Owner getOwner()");
        assertThat(scan(source)).hasSize(1);
        assertThat(scan(source.replace("FetchType.LAZY", "FetchType.EAGER"))).isEmpty();
        assertThat(scan(source.replace("FetchType.LAZY", "FetchType.EAGER")
                .replace("@ManyToOne(fetch=FetchType.EAGER)", "@ManyToOne(targetEntity=LAZY.class)"))).isEmpty();
    }
}
