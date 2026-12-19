package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.ModifyingWithoutClearRule;
import ru.akvine.zond.rules.logical.SqlDestructiveStatementRule;
import ru.akvine.zond.rules.performance.FunctionOnColumnInWhereRule;
import ru.akvine.zond.rules.performance.RepeatedQueryAcrossCallsRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class DatabaseApplicationContextPrecisionTest {
    @TempDir
    public Path directory;

    private static final String AGGREGATE = """
            @Entity class Owner {
                @Id Long id;
                @OneToMany(fetch=FetchType.EAGER, mappedBy="owner") Set<Entry> entries;
            }
            @Entity class Entry { @Id Long id; @ManyToOne Owner owner; }
            interface Owners extends CrudRepository<Owner,Long> {}
            interface Entries extends CrudRepository<Entry,Long> {
                @Query("delete from Entry e where e.owner.id = :key")
                @Modifying @Transactional void remove(@Param("key") Long key);
            }
            class Cleanup {
                Owners owners;
                Entries entries;
                @Transactional public void run(long id) { purge(id); }
                private void purge(long id) {
                    Optional<Owner> candidate = owners.findById(id);
                    if (candidate.isPresent()) {
                        Owner parent = candidate.get();
                        entries.remove(parent.getId());
                        owners.deleteById(parent.getId());
                    }
                }
            }
            """;

    public List<Violation> bulk(String model) {
        return RuleTests.checkProject(new ModifyingWithoutClearRule(), Map.of("Cleanup.java", model));
    }

    @Test
    public void removingOwnerImmediatelyAfterItsChildrenEndsUseOfTheLocalCollection() {
        assertThat(bulk(AGGREGATE)).isEmpty();
        assertThat(bulk(AGGREGATE.replace("delete from Entry e where e.", "delete from Entry where "))).isEmpty();
    }

    @Test
    public void requiresTheSameParentAndAnExactChildPredicate() {
        assertThat(bulk(AGGREGATE.replace("owners.deleteById(parent.getId())", "owners.deleteById(otherId)"))).hasSize(1);
        assertThat(bulk(AGGREGATE.replace("e.owner.id", "e.id"))).hasSize(1);
        assertThat(bulk(AGGREGATE.replace("e.owner.id = :key", "e.owner.id = :key and e.active=true"))).hasSize(1);
        assertThat(bulk(AGGREGATE.replace("owners.deleteById(parent.getId());", ""))).hasSize(1);
    }

    @Test
    public void retainsRiskForOtherManagedEntriesOrCallbacks() {
        assertThat(bulk(AGGREGATE.replace("purge(id);", "entries.findById(id); purge(id);"))).hasSize(1);
        assertThat(bulk(AGGREGATE.replace("Optional<Owner>", "Entry other = entries.findById(id).get(); Optional<Owner>")))
                .hasSize(1);
        assertThat(bulk(AGGREGATE.replace("mappedBy=", "cascade=CascadeType.ALL, mappedBy="))).hasSize(1);
        assertThat(bulk(AGGREGATE.replace("class Owner {", "class Owner { @PreRemove void check() {}"))).hasSize(1);
    }

    @Test
    public void retainsRiskIfAReferenceEscapesOrCollectionIsRead() {
        assertThat(bulk(AGGREGATE.replace("entries.remove", "remember(parent); entries.remove"))).hasSize(1);
        assertThat(bulk(AGGREGATE.replace("owners.deleteById", "audit(parent.entries); owners.deleteById"))).hasSize(1);
        assertThat(bulk(AGGREGATE.replace("owners.deleteById(parent.getId());",
                "owners.deleteById(parent.getId()); use(parent);"))).hasSize(1);
    }

    public List<Violation> repeats(String body, String first, String second) {
        String model = """
                @Entity class Client { @Id Long id; }
                interface ClientRepository extends JpaRepository<Client,Long> {}
                class Limits {
                    ClientRepository clients;
                    public void report(Long id, boolean enabled, boolean other, String key) {
                        %s
                    }
                    private void first(Long id, boolean flag, String name) { %s }
                    private void second(Long id, boolean flag, String name) { %s }
                }
                """.formatted(body, first, second);
        return RuleTests.checkProject(new RepeatedQueryAcrossCallsRule(), Map.of("Limits.java", model));
    }

    @Test
    public void exclusiveBranchesInsideHelpersCannotRepeatTheQuery() {
        String first = "if (flag) { clients.findById(id); }";
        String second = "if (flag) { return; } clients.findById(id);";
        assertThat(repeats("first(id, enabled, key); second(id, enabled, key);", first, second)).isEmpty();
        assertThat(repeats("first(id, enabled, key); second(id, !enabled, key);", first, second)).hasSize(1);
        assertThat(repeats("first(id, enabled, key); second(id, other, key);", first, second)).hasSize(1);
    }

    @Test
    public void bindsConstantsAndActualParametersAcrossCalls() {
        String read = "if (flag) { clients.findById(id); }";
        assertThat(repeats("first(id, true, key); second(id, false, key);", read, read)).isEmpty();
        assertThat(repeats("first(id, true, key); second(id, true, key);", read, read)).hasSize(1);
        assertThat(repeats("first(id, enabled, key); second(id, enabled, key);",
                "if (name == null) { return; } clients.findById(id);",
                "if (name == null) { clients.findById(id); }")).isEmpty();
    }

    @Test
    public void reportsConditionalReadWithLocationAndLowerConfidence() {
        assertThat(repeats("first(id, enabled, key); second(id, enabled, key);",
                "clients.findById(id);", "if (name == null) { return; } clients.findById(id);"))
                .singleElement().satisfies(issue -> {
                    assertThat(issue.message()).contains("second:", "ClientRepository.findById");
                    assertThat(issue.confidence()).isEqualTo(Confidence.SUSPICION);
                });
    }

    @Test
    public void alternativeReadsAndChangedFlagsMustNotBeTreatedAsContradictions() {
        String both = "if (flag) { clients.findById(id); } else { clients.findById(id); }";
        String no = "if (!flag) { clients.findById(id); }";
        assertThat(repeats("first(id, enabled, key); second(id, enabled, key);", both, no)).hasSize(1);
        assertThat(repeats("first(id, enabled, key); enabled = !enabled; second(id, enabled, key);",
                "if (flag) { clients.findById(id); }", no)).hasSize(1);
    }

    @Test
    public void anEarlierShallowTraversalDoesNotHideTheSameQueryFromALaterCaller() {
        String model = """
                @Entity class Client {}
                interface ClientRepository extends JpaRepository<Client,Long> {}
                class Limits {
                    ClientRepository clients;
                    public void longPath(Long id) { a(id); }
                    public void a(Long id) { b(id); }
                    public void b(Long id) { c(id); }
                    public void c(Long id) { d(id); }
                    public void d(Long id) { read(id); }
                    public void read(Long id) { clients.findById(id); }
                    public void check(Long id) { d(id); read(id); }
                }
                """;
        assertThat(RuleTests.checkProject(new RepeatedQueryAcrossCallsRule(), Map.of("Limits.java", model)))
                .extracting(Violation::line).containsExactly(11);
    }

    public List<String> indexed(String ddl, String source) {
        return new ProjectFixture(directory).write("db/migration/V1__schema.sql", ddl)
                .source("Repo.java", source).lines(new FunctionOnColumnInWhereRule());
    }

    @Test
    public void expressionIndexMustBelongToTheAliasInTheQuery() {
        List<String> results = indexed("""
                create table users(id bigint, email varchar(80));
                create table contacts(id bigint, email varchar(80));
                create index users_email on users(lower(email));
                """, """
                interface Repo {
                    @NativeQuery("select u.id from users u join contacts c on c.id=u.id where lower(u.email)=?") int ok();
                    @NativeQuery("select u.id from users u join contacts c on c.id=u.id where lower(c.email)=?") int bad();
                }
                """);
        assertThat(results).containsExactly("Repo.java:3");
    }

    @Test
    public void resolvesJpaJoinThroughActualTableAndColumnMapping() {
        String model = """
                @Entity class Plan { @OneToMany List<Detail> fields; }
                @Entity @Table(name="attributes") class Detail {
                    @Column(name="raw_data_type") String rawType;
                }
                interface Repo {
                    @Query("select p from Plan p join p.fields f where lower(f.rawType) = lower(:type)")
                    List<Plan> find(String type);
                }
                """;
        assertThat(indexed("create index ix on attributes(lower(raw_data_type));", model)).isEmpty();
        assertThat(indexed("create index ix on plans(lower(raw_data_type));", model)).containsExactly("Repo.java:6");
    }

    @Test
    public void droppedPartialSecondaryOrCommentedIndexesDoNotProveCoverage() {
        String source = """
                interface Repo {
                    @NativeQuery("select id from users u where lower(u.email)=?") int find();
                }
                """;
        String index = "create index users_email on users(lower(email));";
        assertThat(indexed(index + " drop index users_email;", source)).containsExactly("Repo.java:2");
        assertThat(indexed("create index users_email on users(lower(email)) where enabled;", source))
                .containsExactly("Repo.java:2");
        assertThat(indexed("create index users_email on users(id, lower(email));", source)).containsExactly("Repo.java:2");
        assertThat(indexed("/* " + index + " */", source)).containsExactly("Repo.java:2");
    }

    @Test
    public void doesNotMatchOrderingExpressionsAsPredicates() {
        assertThat(indexed("create table users (id bigint);", """
                interface Repo {
                    @NativeQuery("select id from users where id>1 order by lower(email)='x'") int sort();
                    @NativeQuery("select id from users where lower(email)='x' order by id") int filter();
                }
                """)).containsExactly("Repo.java:3");
    }

    @Test
    public void indexOfAnotherSpringApplicationCannotSuppressTheLocalWarning() {
        String query = """
                @SpringBootApplication class Main {}
                interface Repo {
                    @NativeQuery("select id from users u where lower(u.email)=?") int find();
                }
                """;
        List<Violation> issues = new ProjectFixture(directory)
                .write("first/pom.xml", "<project/>")
                .write("second/pom.xml", "<project/>")
                .write("first/src/main/resources/db/migration/V1__index.sql", "create index ix on users(lower(email));")
                .source(directory.resolve("first/src/main/java/A.java").toString(), query)
                .source(directory.resolve("second/src/main/java/B.java").toString(), query)
                .check(new FunctionOnColumnInWhereRule());
        assertThat(issues).singleElement().satisfies(issue -> assertThat(issue.file().getFileName().toString()).isEqualTo("B.java"));
    }

    @Test
    public void postgresTextCastIsDistinctFromAnUnrelatedIndexedExpression() {
        String query = """
                interface Repo {
                    @NativeQuery("select id from users u where lower(u.email)=?") int find();
                }
                """;
        assertThat(indexed("create index ix on users using btree (lower((email)::text));", query)).isEmpty();
        assertThat(indexed("create index ix on users (lower(trim(email)));", query)).containsExactly("Repo.java:2");
    }

    private static final String SCHEMA = """
            DROP TABLE IF EXISTS child;
            DROP TABLE IF EXISTS parent;
            CREATE TABLE parent(id INTEGER PRIMARY KEY);
            CREATE TABLE child(id INTEGER PRIMARY KEY, parent_id INTEGER REFERENCES parent(id));
            """;

    public ProjectFixture initializer(String url) {
        return new ProjectFixture(directory).write("src/main/resources/application.properties",
                "spring.datasource.url=" + url + "\nspring.sql.init.mode=always\n");
    }

    @Test
    public void startupScriptMayRecreateAnInMemorySchemaInDependencyOrder() {
        assertThat(initializer("jdbc:h2:mem:cards").write("src/main/resources/schema.sql", SCHEMA)
                .lines(new SqlDestructiveStatementRule())).isEmpty();
    }

    @Test
    public void laterDropOfTheSameTableIsNotPartOfInitialization() {
        assertThat(initializer("jdbc:h2:mem:cards").write("src/main/resources/schema.sql",
                SCHEMA + "INSERT INTO parent VALUES (1);\nDROP TABLE IF EXISTS parent;")
                .lines(new SqlDestructiveStatementRule())).containsExactly("schema.sql:6");
    }

    @Test
    public void explicitPersistentDataSourceAndProductionOverridesPreserveWarnings() {
        assertThat(initializer("jdbc:h2:file:./store").write("src/main/resources/schema.sql", SCHEMA)
                .lines(new SqlDestructiveStatementRule())).containsExactly("schema.sql:1", "schema.sql:2");
        assertThat(initializer("jdbc:h2:mem:cards")
                .write("src/main/resources/application-prod.properties", "spring.datasource.url=jdbc:postgresql://db/cards")
                .write("src/main/resources/schema.sql", SCHEMA)
                .lines(new SqlDestructiveStatementRule())).containsExactly("schema.sql:1", "schema.sql:2");
    }

    @Test
    public void versionedMigrationCannotBeMistakenForAnInMemoryBootstrap() {
        assertThat(initializer("jdbc:h2:mem:cards").write("db/migration/V2__reset.sql", SCHEMA)
                .lines(new SqlDestructiveStatementRule())).containsExactly("V2__reset.sql:1", "V2__reset.sql:2");
    }
}
