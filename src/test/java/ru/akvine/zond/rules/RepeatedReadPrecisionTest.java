package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.RepeatedQueryAcrossCallsRule;
import ru.akvine.zond.rules.performance.RepeatedQueryInMethodRule;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class RepeatedReadPrecisionTest {
    private static final String STORE = """
            import java.util.*;
            interface Orders extends JpaRepository<Order, Long> {
                Order findByStatus(long id);
                boolean existsById(long id);
            }
            class Report {
                Orders rows;
                Orders archive;
                EntityManager em;
                public void run(long id, boolean enabled, Entry customer) {
                    long copy = id;
                    Entry alias = customer;
                    Orders data = rows;
                    List<Long> log = new ArrayList<>();
                    %s
                }
                public void load(long value) { rows.findByStatus(value); }
                public void backup(long value) { archive.findByStatus(value); }
                public void touch(long id) { rows.save(id); }
            }
            """;
    private final RepeatedQueryInMethodRule direct = new RepeatedQueryInMethodRule();
    private final RepeatedQueryAcrossCallsRule across = new RepeatedQueryAcrossCallsRule();

    public List<Violation> local(String operations) {
        return RuleTests.checkProject(direct, Map.of("Report.java", STORE.formatted(operations)));
    }

    public List<Violation> delegated(String operations) {
        return RuleTests.checkProject(across, Map.of("Report.java", STORE.formatted(operations)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "rows.findByStatus(id); log.add(id); data.findByStatus(copy);",
            "rows.findByStatus(1L); this.rows.findByStatus(1L);",
            "rows.findByStatus(customer.getId()); log.clear(); rows.findByStatus(alias.getId());",
            "id++; rows.findByStatus(id); rows.findByStatus(id);",
            "rows.findByStatus(id); rows.findByStatus((id)); id++;",
            "if (id <= 1) { rows.findByStatus(id); } if (0 < id) { rows.findByStatus(id); }",
            "rows.findByStatus(copy); id++; rows.findByStatus(copy);",
            "if (enabled) { rows.findByStatus(id); } if (enabled) { rows.findByStatus(id); }"
    })
    public void comparesValuesAndIgnoresUnrelatedChanges(String operations) {
        assertThat(local(operations)).hasSize(1);
        assertThat(delegated(operations)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "rows.findByStatus(id); archive.findByStatus(id);",
            "rows.findByStatus(id++); rows.findByStatus(id++);",
            "rows.findByStatus(cursor.getAndIncrement()); rows.findByStatus(cursor.getAndIncrement());",
            "rows.findByStatus(customer.getId()); alias.setId(id); rows.findByStatus(customer.getId());",
            "rows.findByStatus(id); touch(id); rows.findByStatus(id);",
            "rows.findByStatus(id); id++; rows.findByStatus(id);",
            "rows.findByStatus(id); rows.findByStatus(2L);",
            "if (id == 1) { rows.findByStatus(id); } if (id == 2) { rows.findByStatus(id); }",
            "if (id <= 1) { rows.findByStatus(id); } if (1 < id) { rows.findByStatus(id); }",
            "if (enabled) { rows.findByStatus(id); } if (enabled) { return; } rows.findByStatus(id);",
            "if (enabled && id >= 3) { rows.findByStatus(id); } if (id < 3) { rows.findByStatus(id); }",
            "if (false) { rows.findByStatus(id); } rows.findByStatus(id);",
            "try { rows.findByStatus(id); } catch (Exception ex) { rows.findByStatus(id); }",
            "if (enabled) { rows.findByStatus(id); return; } rows.findByStatus(id);",
            "rows.findByStatus(id); Runnable read = () -> rows.findByStatus(id);"
    })
    public void rejectsIncompatibleOrChangingReads(String operations) {
        assertThat(local(operations)).isEmpty();
    }

    @Test
    public void identicalSignaturesDoNotUnifyDifferentRepositoryInstances() {
        assertThat(delegated("load(id); backup(id);")).isEmpty();
        assertThat(delegated("load(id); load(copy);")).hasSize(1);
        assertThat(delegated("load(id); rows.findByStatus(copy);")).hasSize(1);
        assertThat(delegated("load(1L); load(1L);")).hasSize(1);
        assertThat(delegated("load(customer.getId()); alias.setId(id); load(customer.getId());")).isEmpty();
        assertThat(delegated("load(id); touch(copy); load(id);")).isEmpty();
    }

    @Test
    public void conditionsInsideDelegatesAreBoundToActualValues() {
        String model = STORE.replace("rows.findByStatus(value);", "if (value < 4) { rows.findByStatus(value); }");
        assertThat(RuleTests.check(across, model.formatted("load(4L); load(4L);"))).isEmpty();
        assertThat(RuleTests.check(across, model.formatted("load(3L); load(3L);"))).hasSize(1);
        assertThat(RuleTests.check(across,
                model.formatted("if (id >= 4) { load(id); } rows.findByStatus(id);"))).isEmpty();
        assertThat(RuleTests.check(across,
                model.formatted("if (id >= 3) { load(id); } rows.findByStatus(id);")))
                .singleElement().extracting(Violation::confidence).isEqualTo(Confidence.SUSPICION);
    }

    @Test
    public void distinguishesAFirstLevelHitFromAnExistenceCheckOrEviction() {
        String model = STORE.replace("public void run", "@Transactional public void run");
        String pair = "rows.findById(id); rows.findById(id);";
        assertThat(RuleTests.check(direct, model.formatted(pair))).isEmpty();
        assertThat(RuleTests.check(direct, model.formatted("em.clear(); " + pair))).isEmpty();
        assertThat(RuleTests.check(direct, model.formatted(pair.replace("; ", "; em.clear(); ")))).hasSize(1);
        assertThat(RuleTests.check(direct, model.formatted(pair.replace("findById", "existsById")))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "@Lock(PESSIMISTIC_WRITE)", "@Modifying", "@Cacheable(\"orders\")",
            "@Query(\"select * from orders where id=? for update\")",
            "@Query(\"select nextval('invoice') from orders\")"
    })
    public void avoidsReplacingLocksVolatileReadsAndCacheHits(String annotation) {
        String model = STORE.replace("Order findByStatus", annotation + " Order findByStatus")
                .formatted("rows.findByStatus(id); rows.findByStatus(id);");
        assertThat(RuleTests.checkProject(direct, Map.of("Report.java", model))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Map.of(\"id\", id)", "new MapSqlParameterSource(\"id\", id)",
            "new MapSqlParameterSource().addValue(\"id\", id)",
            "new Object[]{id}", "Collections.singletonMap(\"id\", id)"
    })
    public void keepsNamedBindingsAndObjectArraysInOrder(String argument) {
        String model = """
                import java.util.*;
                class Bills {
                    NamedParameterJdbcTemplate jdbc;
                    public void run(long id, long other) {
                        jdbc.queryForObject("select total from bills where id=:id", %s, Long.class);
                        jdbc.queryForObject("select total from bills where id=:id", %s, Long.class);
                    }
                }
                """;
        assertThat(RuleTests.check(direct, model.formatted(argument, argument))).hasSize(1);
        assertThat(RuleTests.check(direct, model.formatted(argument, argument.replace("id", "other")))).isEmpty();
    }

    @Test
    public void literalValuesStayOutOfBothTheMessageAndThePath() {
        String model = """
                class Ledger {
                    JdbcTemplate jdbc;
                    public void run() {
                        jdbc.queryForList("select id from ledger where email=?", "sensitive@example.org");
                        jdbc.queryForList("select id from ledger where email=?", "sensitive@example.org");
                    }
                }
                """;
        assertThat(RuleTests.check(direct, model)).singleElement().satisfies(issue -> {
            assertThat(issue.message()).doesNotContain("sensitive@", "select id");
            assertThat(issue.steps()).isEmpty();
        });
        direct.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(RuleTests.check(direct, model)).singleElement().satisfies(issue -> {
            assertThat(issue.reportMessage()).doesNotContain("sensitive@", "select id");
            assertThat(issue.steps()).extracting(Violation.Step::line).containsExactly(4, 5);
        });
    }

    @Test
    public void matchesH2ReadsThroughTwoDaosOnTheSameDataSource() throws SQLException {
        String sql = "select total from ledger where id=?";
        String update = "update ledger set total=total+1 where id=?";
        String model = """
                class Ledger {
                    JdbcTemplate jdbc;
                    public void report(long id) {
                        first(id);
                        %s
                        second(id);
                    }
                    public long first(long id) { return jdbc.queryForObject("%s", Long.class, id); }
                    public long second(long id) { return jdbc.queryForObject("%s", Long.class, id); }
                    public void change(long id) { jdbc.update("%s", id); }
                }
                """;
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:repeated_reads")) {
            JdbcTemplate jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            jdbc.execute("create table ledger(id bigint primary key, total bigint)");
            jdbc.update("insert into ledger values (?,?)", 1, 150);
            for (boolean changed : List.of(false, true)) {
                Long first = jdbc.queryForObject(sql, Long.class, 1);
                if (changed) {
                    jdbc.update(update, 1);
                }
                Long second = jdbc.queryForObject(sql, Long.class, 1);
                String source = model.formatted(changed ? "change(id);" : "", sql, sql, update);
                assertThat(RuleTests.check(across, source)).hasSize(first.equals(second) ? 1 : 0);
            }
        }
    }

    public static final String SERVICES = """
            interface Users extends JpaRepository<User, Long> {}
            @Service class Billing {
                @Autowired %s Users billingUsers;
                public User load(long code) { return billingUsers.findById(code); }
            }
            @Service class Shipping {
                final Users shippingUsers;
                public Shipping(%s Users input) { this.shippingUsers = input; }
                public User select(long id) { return shippingUsers.findById(id); }
            }
            class Report {
                Billing billing;
                Shipping shipping;
                public void run(long id) {
                    billing.load(id);
                    shipping.select(id);
                }
            }
            """;

    @Test
    public void resolvesOneSpringDataBeanAcrossFieldsAndConstructorArguments() {
        String main = "@Qualifier(\"main\")";
        String alternate = "@Qualifier(\"alternate\")";
        assertThat(readsAcrossBeans(SERVICES.formatted("", ""))).hasSize(1);
        assertThat(readsAcrossBeans(SERVICES.formatted(main, main))).hasSize(1);
        assertThat(readsAcrossBeans(SERVICES.formatted(main, alternate))).isEmpty();
        assertThat(readsAcrossBeans(SERVICES.formatted("", alternate))).isEmpty();
        assertThat(readsAcrossBeans(SERVICES.formatted("", "").replace("@Service", ""))).isEmpty();
        assertThat(readsAcrossBeans(SERVICES.formatted("", "") + """
                @Configuration class Config {
                    @Bean public Users archive() { return create(); }
                }
                """)).isEmpty();
    }

    public List<Violation> readsAcrossBeans(String model) {
        return RuleTests.checkProject(across, Map.of("Services.java", model));
    }

    @Test
    public void theDataVersionChangesOnlyOnWritesBetweenTheTwoReads() {
        String model = """
                interface Orders extends JpaRepository<Order, Long> {}
                class Report {
                    Orders orders;
                    public void report(Long id, boolean enabled) {
                        first(id, enabled);
                        second(id, %s);
                    }
                    public void first(Long key, boolean write) { %s orders.findById(key); %s }
                    public void second(Long key, boolean write) { %s orders.findById(key); %s }
                    public void store(Long id) { orders.save(new Order(id)); }
                }
                """;
        String change = "store(key);";
        String conditional = "if (write) { store(key); }";
        assertThat(readsAcrossBeans(model.formatted("enabled", change, "", "", change))).hasSize(1);
        assertThat(readsAcrossBeans(model.formatted("enabled", "", change, "", ""))).isEmpty();
        assertThat(readsAcrossBeans(model.formatted("enabled", "", "", change, ""))).isEmpty();
        assertThat(readsAcrossBeans(model.formatted("true", "", "", conditional, ""))).isEmpty();
        assertThat(readsAcrossBeans(model.formatted("false", "", "", conditional, ""))).hasSize(1);
        assertThat(readsAcrossBeans(model.formatted("enabled", "", conditional, conditional, "")))
                .singleElement().extracting(Violation::confidence).isEqualTo(Confidence.SUSPICION);
        assertThat(readsAcrossBeans(model.formatted("!enabled", "", conditional, conditional, ""))).isEmpty();
        assertThat(readsAcrossBeans(model.formatted("enabled", "", "if (key < 2) { store(key); }",
                "if (key >= 2) { store(key); }", ""))).isEmpty();
    }

    @Test
    public void separatesMutationOfAnObjectFromAssignmentToItsParameter() {
        String model = STORE.replace("public void touch(long id) { rows.save(id); }", """
                public void rename(Entry target) { target.setId(5); }
                public void replace(Entry target) { target = new Entry(5); }
                """);
        String body = "load(customer.getId()); %s(alias); load(customer.getId());";
        assertThat(readsAcrossBeans(model.formatted(body.formatted("rename")))).isEmpty();
        assertThat(readsAcrossBeans(model.formatted(body.formatted("replace")))).hasSize(1);
    }

    @Test
    public void keepsThePhysicalQueryInsideARepositoryWrapper() {
        String model = """
                @Repository class LedgerRepository {
                    JdbcTemplate jdbc;
                    public void findDetails(long entry, long time) { getTotal(entry); }
                    public void getTotal(long value) {
                        jdbc.queryForObject("select total from ledger where id=?", Long.class, value);
                    }
                    public void findBalance(long key) {
                        jdbc.queryForObject("select total from ledger where id=?", Long.class, key);
                    }
                }
                class Export {
                    LedgerRepository ledger;
                    public void run(long id, long other) {
                        first(id);
                        second(%s);
                    }
                    public void first(long value) { ledger.findDetails(value, 9); }
                    public void second(long value) { ledger.findBalance(value); }
                }
                """;
        assertThat(readsAcrossBeans(model.formatted("id"))).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("LedgerRepository.findBalance").doesNotContain("select total");
        });
        assertThat(readsAcrossBeans(model.formatted("other"))).isEmpty();
        assertThat(readsAcrossBeans(model.formatted("id").replace("Long.class, key", "String.class, key"))).isEmpty();
    }

    @Test
    public void reportsOneIssuePerRepeatedKeyIncludingDelegatesInsideOneExpression() {
        String model = STORE.replace("public void load(long value) { rows.findByStatus(value); }",
                "public Order load(long value) { return rows.findByStatus(value); }");
        assertThat(readsAcrossBeans(model.formatted("load(id); load(id); load(id);"))).hasSize(1);
        assertThat(readsAcrossBeans(model.formatted("send(load(id), load(id));"))).hasSize(1);
        assertThat(readsAcrossBeans(model.formatted("send(enabled ? load(id) : load(id));"))).isEmpty();
        assertThat(readsAcrossBeans(model.formatted("load(id); load(id); load(4L); load(4L);"))).hasSize(2);
    }
}
