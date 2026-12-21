package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.ModifyingWithoutClearRule;
import ru.akvine.zond.rules.logical.QueryParameterMismatchRule;
import ru.akvine.zond.rules.performance.FunctionOnColumnInWhereRule;
import ru.akvine.zond.rules.performance.RepeatedQueryAcrossCallsRule;
import ru.akvine.zond.rules.security.SqlConcatenationRule;

public class JavaDatabaseReviewPrecisionTest {
    private static final String ENTRIES = """
            @Entity class Entry { Long id; }
            interface EntryRepository extends JpaRepository<Entry, Long> {
                @Modifying @Transactional @Query("delete from Entry e where e.id = :id")
                void removeExpired(long id);
            }
            """;

    public List<Violation> check(String model) {
        return RuleTests.checkProject(new ModifyingWithoutClearRule(), Map.of("Store.java", model));
    }

    @Test
    public void pureInsertIsDifferentFromUpdatingAnExistingRow() {
        String model = """
                interface QueueRepository extends JpaRepository<Event, Long> {
                    @Modifying @NativeQuery("/* update */ INSERT INTO log VALUES ('delete')")
                    int logEvent();
                    @Modifying @Query(value = "insert into queue values (:id) "
                            + "on conflict (id) do nothing", nativeQuery = true)
                    int enqueue(long id);
                    @Modifying @NativeQuery("insert into queue values (:id) on conflict (id) do update set n=1")
                    int upsert(long id);
                    @Modifying @NativeQuery("with old as (delete from queue returning id) insert into log select * from old")
                    int move();
                    @Modifying @NativeQuery("insert into queue values (1) on duplicate key update n=1")
                    int overwrite();
                }
                """;
        assertThat(check(model)).extracting(Violation::message).satisfiesExactly(
                text -> assertThat(text).contains("upsert"),
                text -> assertThat(text).contains("move"),
                text -> assertThat(text).contains("overwrite"));
    }

    @Test
    public void readsClearFlagAsAnExpressionAndIgnoresSpringDataJdbc() {
        String model = """
                interface EntryRepository extends JpaRepository<Entry, Long> {
                    @Modifying(clearAutomatically = !false) @Query("delete from Entry")
                    void cleared();
                    @Modifying(clearAutomatically = false, flushAutomatically = true) @Query("delete from Entry")
                    void flushed();
                }
                """;
        assertThat(check(model)).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("flushed");
            assertThat(issue.confidence()).isEqualTo(Confidence.SUSPICION);
        });
        assertThat(check("import org.springframework.data.jdbc.repository.query.Modifying;\n" + model)).isEmpty();
    }

    @Test
    public void scheduledReadAndCleanupMayRunInSeparateTransactions() {
        String job = """
                class Cleanup {
                    EntryRepository entries;
                    @Scheduled(fixedRate=1000)
                    public void run() {
                        List<Long> ids = entries.findAll().stream().map(Entry::getId).toList();
                        entries.removeExpired(ids.get(0));
                    }
                }
                """;
        assertThat(check(ENTRIES + job)).isEmpty();
        assertThat(check(ENTRIES + job.replace("@Scheduled", "@Transactional @Scheduled"))).hasSize(1);
    }

    @Test
    public void separateStoreTransactionDoesNotInheritTheOuterRead() {
        String model = """
                class Store {
                    EntryRepository entries;
                    @Transactional(propagation = Propagation.REQUIRES_NEW)
                    public void remove(long id) { entries.removeExpired(id); }
                }
                class Service {
                    Store store;
                    EntryRepository entries;
                    @Transactional public void run(long id) {
                        Entry entry = entries.findById(id).orElseThrow();
                        store.remove(id);
                        log(entry);
                    }
                }
                """;
        assertThat(check(ENTRIES + model)).isEmpty();
        assertThat(check(ENTRIES + model.replace("REQUIRES_NEW", "REQUIRED")))
                .singleElement().satisfies(issue -> assertThat(issue.confidence()).isNull());
    }

    @Test
    public void requiresNewCanLoadAnEntityBeforeItsOwnDelete() {
        String model = """
                class Store {
                    EntryRepository entries;
                    @Transactional(propagation = Propagation.REQUIRES_NEW)
                    public void remove(long id) {
                        entries.findById(id);
                        entries.removeExpired(id);
                    }
                }
                """;
        assertThat(check(ENTRIES + model)).hasSize(1);
        assertThat(check(ENTRIES + model.replace("entries.findById(id);", ""))).isEmpty();
    }

    @Test
    public void eagerCollectionOnLoadedParentIntroducesStaleChildren() {
        String model = """
                @Entity class Owner { @OneToMany(fetch=FetchType.EAGER) Set<Entry> items; }
                interface OwnerRepository extends JpaRepository<Owner, Long> {}
                class Cleanup {
                    OwnerRepository owners;
                    EntryRepository entries;
                    @Transactional public void run(long id) {
                        Optional<Owner> owner = owners.findById(id);
                        entries.removeExpired(id);
                    }
                }
                """;
        assertThat(check(ENTRIES + model)).hasSize(1);
        assertThat(check(ENTRIES + model.replace("EAGER", "LAZY"))).isEmpty();
    }

    @Test
    public void transactionOnServiceInterfaceAppliesToImplementationAndItsPrivateHelper() {
        String model = """
                interface Service { @Transactional void rotate(long id); }
                class ServiceImpl implements Service {
                    EntryRepository entries;
                    public void rotate(long id) {
                        remove(id);
                        entries.save(new Entry());
                    }
                    private void remove(long id) { entries.removeExpired(id); }
                }
                """;
        String definitions = ENTRIES.replace("@Transactional ", "");
        assertThat(check(definitions + model)).isEmpty();
        assertThat(check(definitions + model.replace("remove(id);", "entries.findById(id); remove(id);"))).hasSize(1);
    }

    @Test
    public void earlierHelperAndEveryCallerAreConsidered() {
        String model = """
                class Cleanup {
                    EntryRepository entries;
                    @Transactional public void safe(long id) { entries.removeExpired(id); }
                    @Transactional public void stale(long id) {
                        warmup(id);
                        entries.removeExpired(id);
                    }
                    private void warmup(long id) { entries.findById(id); }
                }
                """;
        assertThat(check(ENTRIES + model)).hasSize(1);
        assertThat(check(ENTRIES + model.replace("warmup(id);", ""))).isEmpty();
    }

    @Test
    public void explicitEntityManagerClearIsDifferentFromClearingACollection() {
        String model = """
                class Cleanup {
                    EntityManager context;
                    EntryRepository entries;
                    @Transactional public void run(long id) {
                        entries.findById(id);
                        entries.removeExpired(id);
                        context.clear();
                    }
                }
                """;
        assertThat(check(ENTRIES + model)).isEmpty();
        assertThat(check(ENTRIES + model.replace("EntityManager", "List<String>"))).hasSize(1);
    }

    @Test
    public void deepHandlerChainReachesTheEntryPointBeforeDeciding() {
        String model = """
                class EventHandler {
                    EntryRepository entries;
                    public void receive(long id) { process(id); }
                    private void process(long id) { authorize(id); }
                    private void authorize(long id) { route(id); }
                    private void route(long id) { handle(id); }
                    private void handle(long id) { dispatch(id); }
                    private void dispatch(long id) { remove(id); }
                    private void remove(long id) { entries.removeExpired(id); }
                }
                """;
        assertThat(check(ENTRIES + model)).isEmpty();
        String transactional = model.replace("public void receive", "@Transactional public void receive")
                .replace("process(id);", "entries.findById(id); process(id);");
        assertThat(check(ENTRIES + transactional))
                .singleElement().satisfies(issue -> assertThat(issue.confidence()).isNull());
    }

    @Test
    public void earlierSelfInvocationDoesNotCreateANewTransaction() {
        String model = """
                class Cleanup {
                    EntryRepository entries;
                    @Transactional public void run(long id) {
                        load(id);
                        entries.removeExpired(id);
                    }
                    @Transactional(propagation = Propagation.REQUIRES_NEW)
                    public void load(long id) { entries.findById(id); }
                }
                """;
        assertThat(check(ENTRIES + model)).hasSize(1);
    }

    @Test
    public void jpqlCanUpdateADifferentEntityThanTheRepositoryDomainType() {
        String model = """
                @Entity class Owner { Long id; }
                interface OwnerRepository extends JpaRepository<Owner, Long> {}
                class Cleanup {
                    OwnerRepository owners;
                    EntryRepository entries;
                    @Transactional public void run(long id) {
                        owners.findById(id);
                        entries.removeExpired(id);
                    }
                }
                """;
        assertThat(check(ENTRIES + model)).isEmpty();
        assertThat(check(ENTRIES.replace("from Entry", "from Owner") + model)).hasSize(1);
    }

    @Test
    public void importsSeparateRepositoriesWithMatchingSimpleNames() {
        Map<String, String> files = Map.of(
                "main/EntryRepository.java", "package main; " + ENTRIES.replace("interface Entry", "public interface Entry"),
                "other/EntryRepository.java", """
                        package other;
                        public interface EntryRepository extends JpaRepository<Unrelated, Long> {}
                        class Unrelated {}
                        """,
                "store/Service.java", """
                        package store;
                        import main.EntryRepository;
                        class Service {
                            EntryRepository entries;
                            other.EntryRepository audit;
                            @Transactional public void run(long id) {
                                audit.findById(id);
                                entries.removeExpired(id);
                            }
                        }
                        """);
        assertThat(RuleTests.checkProject(new ModifyingWithoutClearRule(), files)).isEmpty();
    }

    @Test
    public void queryNamesAreComparedWithTheExplicitBinding() {
        String model = """
                interface StatisticsRepository extends JpaRepository<Stat, Long> {
                    @Query("from Stat s where s.state in :states and s.kind = :actionType")
                    List<Stat> get(@Param("states") List<State> states, @Param("action") Type actionType);
                    @Query("from Stat s where s.plan.id = :id")
                    List<Stat> list(@Param("id") Long id, @Param("owner") String owner);
                }
                """;
        List<Violation> findings = RuleTests.check(new QueryParameterMismatchRule(), model);
        assertThat(findings).extracting(Violation::line).containsExactly(2, 4);
        assertThat(findings.getFirst().message()).contains(":actionType", "@Param(\"action\")");
        assertThat(findings.getLast().message()).contains("@Param(\"owner\")", "не используется");
        String fixed = model.replace(":actionType", ":action")
                .replace("s.plan.id = :id", "s.plan.id = :id and s.owner = :owner");
        assertThat(RuleTests.lines(new QueryParameterMismatchRule(), fixed)).isEmpty();
    }

    @Test
    public void sameClientLookupInTwoServicesIsReusedOnlyWithinASharedTransaction() {
        String model = """
                @Entity class Client {}
                interface ClientRepository extends JpaRepository<Client, Long> {}
                class Service {
                    ClientRepository clients;
                    public void export(long id) {
                        listCodes(id);
                        listTeams(id);
                    }
                    public void listCodes(long id) { clients.findById(id); }
                    public void listTeams(long id) { clients.findById(id); }
                }
                """;
        RepeatedQueryAcrossCallsRule rule = new RepeatedQueryAcrossCallsRule();
        assertThat(RuleTests.checkProject(rule, Map.of("Service.java", model))).hasSize(1);
        String transactional = model.replace("public void export", "@Transactional public void export");
        assertThat(RuleTests.checkProject(rule, Map.of("Service.java", transactional))).isEmpty();
    }

    @Test
    public void lowerOfColumnIsDifferentFromLowerOfParameter(@TempDir Path dir) {
        List<String> lines = new ProjectFixture(dir).source("Repo.java", """
                interface Repo {
                    @Query("select p.name from Plan p join p.fields f where lower(f.rawType) = lower(:type)")
                    List<String> names(String type);
                    @Query("select p.name from Plan p join p.fields f where f.rawType = lower(:type)")
                    List<String> normalized(String type);
                    @Query("select p.name from Plan p where p.flag = 'upper(name) = x' /* lower(rawType) = y */")
                    List<String> comments();
                }
                """).lines(new FunctionOnColumnInWhereRule());
        assertThat(lines).containsExactly("Repo.java:2");
    }

    @Test
    public void numericLimitIsDifferentFromAnIdentifierSuppliedInAMessage() {
        String model = """
                class Consumer {
                    JdbcTemplate jdbc;
                    @JmsListener(destination="reports")
                    public void report(@Payload String table) {
                        jdbc.queryForList("select id from " + table);
                    }
                    @JmsListener(destination="pageSize")
                    public void page(@Payload int limit) {
                        jdbc.queryForList("select id from reports limit " + limit);
                    }
                }
                """;
        assertThat(RuleTests.lines(new SqlConcatenationRule(), model)).containsExactly(5);
    }

    @Test
    public void onlyReferencedFormatArgumentsAffectTheQuery() {
        String model = """
                @RestController class Reports {
                    JdbcTemplate database;
                    @GetMapping("/reports")
                    public void report(@RequestParam String sort, @RequestParam int limit) {
                        String pattern = "select id from report order by %s limit %d";
                        database.queryForList(String.format(Locale.ROOT, pattern, sort, limit));
                        database.queryForList("select id from report order by %2$s".formatted("id", sort));
                        database.queryForList("select id from report order by %1$s".formatted("id", sort));
                        database.queryForList("select id from report where label like '%%' limit %d".formatted(limit));
                        database.queryForList("select id from report where title = ?", sort);
                        database.queryForList("select id from report order by " + "%1$s".formatted("id", sort));
                        logger.info("select id from report order by %s".formatted(sort));
                    }
                }
                """;
        assertThat(RuleTests.lines(new SqlConcatenationRule(), model)).containsExactly(6, 7);
    }

    @Test
    public void builderIsReadAtExecutionAndInTheBranchThatUsesIt() {
        String model = """
                class Reports {
                    Statement statement;
                    @JmsListener(destination="reports")
                    public void run(@Payload String sort, boolean dynamic) {
                        StringBuilder sql = new StringBuilder("select id from reports");
                        statement.executeQuery(sql.toString());
                        if (dynamic) {
                            sql.append(" order by ").append(sort);
                        }
                        if (!dynamic) {
                            statement.executeQuery(sql.toString());
                        }
                        statement.executeQuery(sql.toString());
                    }
                }
                """;
        assertThat(RuleTests.lines(new SqlConcatenationRule(), model)).containsExactly(13);
    }

    @Test
    public void queryAssemblyDoesNotTreatBoundValuesOrOtherReceiversAsQueryText() {
        String model = """
                @RestController class Reports {
                    EntityManager em;
                    Connection connection;
                    ReportCache cache;
                    @GetMapping("/reports")
                    public void run(@RequestParam String name) {
                        em.createQuery(new StringBuilder("from Report r order by ").append(name).toString());
                        em.createQuery("from Report r where r.name = :name").setParameter("name", name);
                        String sql = "select id from report order by %s".formatted(name);
                        connection.prepareStatement(sql);
                        cache.queryForList(sql);
                        String allowed = "title".equals(name) ? "title" : "id";
                        connection.prepareStatement("select id from report order by %s".formatted(allowed));
                    }
                }
                """;
        assertThat(RuleTests.lines(new SqlConcatenationRule(), model)).containsExactly(7, 10);
    }

    @Test
    public void concatenationDoesNotReportTwiceWhenTheQueryIsUsed() {
        String model = """
                @RestController class Reports {
                    JdbcTemplate jdbc;
                    @GetMapping("/reports")
                    public void run(@RequestParam String field) {
                        String value = field;
                        String query = "select id from report order by " + value;
                        jdbc.queryForList(query);
                        jdbc.queryForList("select id from report order by " + field);
                    }
                }
                """;
        assertThat(RuleTests.lines(new SqlConcatenationRule(), model)).containsExactly(6, 8);
    }

    @Test
    public void inputPassedAcrossMethodsIsReportedAsARisk() {
        String model = """
                @RestController class Reports {
                    Connection connection;
                    @GetMapping("/reports")
                    public void run(@RequestParam String sort) {
                        fetch(sort);
                    }
                    private void fetch(String field) {
                        String sql = "select id from reports order by %s".formatted(field);
                        connection.prepareStatement(sql);
                    }
                }
                """;
        assertThat(RuleTests.check(new SqlConcatenationRule(), model)).singleElement().satisfies(issue -> {
            assertThat(issue.line()).isEqualTo(9);
            assertThat(issue.confidence()).isEqualTo(Confidence.PROBABLE);
        });
        assertThat(RuleTests.check(new SqlConcatenationRule(), model.replace("fetch(sort);", "fetch(\"id\");")))
                .isEmpty();
    }
}
