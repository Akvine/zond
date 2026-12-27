package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.logical.DynamicPropertySourceParameterRule;
import ru.akvine.zond.rules.logical.EarlyContainerPortRule;
import ru.akvine.zond.rules.logical.EmptyDynamicPropertyNameRule;
import ru.akvine.zond.rules.logical.InstanceDynamicPropertySourceRule;
import ru.akvine.zond.rules.logical.InvalidContainerTypeRule;
import ru.akvine.zond.rules.logical.NullDynamicPropertySupplierRule;
import ru.akvine.zond.rules.logical.PreemptiveTestRollbackRule;
import ru.akvine.zond.rules.logical.ServerTestRollbackRule;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class SpringTestContextPrecisionTest {
    private static final Path FILE = Path.of("src/test/java/OrderTest.java");
    private static final String PROPS = """
            import org.springframework.test.context.*;
            class OrderTest {
                @DynamicPropertySource %s
            }
            """;
    private static final String SERVER = """
            import org.springframework.boot.test.web.client.TestRestTemplate;
            @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
            @Transactional class OrderTest {
                @Autowired TestRestTemplate client;
                @Test public void add() { %s }
            }
            """;
    private static final String TIMEOUT = """
            import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
            import org.springframework.jdbc.core.JdbcTemplate;
            @JdbcTest class OrderTest {
                @Autowired JdbcTemplate db;
                @Test public void add() {
                    assertTimeoutPreemptively(Duration.ofMillis(120), () -> { %s });
                }
                public void write() { db.update("delete from orders"); }
            }
            """;
    private static final String REDIS = """
            import org.testcontainers.junit.jupiter.*;
            import org.testcontainers.containers.GenericContainer;
            @Testcontainers class OrderTest {
                @Container static final GenericContainer<?> db = new GenericContainer<>("redis:7").withExposedPorts(6379);
                %s
            }
            """;

    @Test
    public void checksRealSpringSignatureAndRegistration() {
        String program = PROPS.formatted("private void register(Object registry) {}");
        assertThat(RuleTests.check(new InstanceDynamicPropertySourceRule(), FILE, program)).hasSize(1);
        assertThat(RuleTests.check(new DynamicPropertySourceParameterRule(), FILE, program)).hasSize(1);
        assertThat(RuleTests.check(new DynamicPropertySourceParameterRule(), FILE,
                PROPS.formatted("public static void register(DynamicPropertyRegistry... registries) {}"))).hasSize(1);
        String unrelated = program.replace("org.springframework.test.context.*", "internal.DynamicPropertySource");
        assertThat(RuleTests.check(new InstanceDynamicPropertySourceRule(), FILE, unrelated)).isEmpty();
        assertThat(RuleTests.check(new DynamicPropertySourceParameterRule(), FILE, unrelated)).isEmpty();
    }

    @Test
    public void distinguishesMissingSupplierFromItsResult() {
        String source = PROPS.formatted("""
                private static void set(DynamicPropertyRegistry r) {
                    DynamicPropertyRegistry alias = r;
                    alias.add(" ", () -> 1);
                    r.add("path", () -> null);
                    r.add("key", (Supplier<?>) null);
                    if (false) { r.add("", null); }
                }
                """);
        assertThat(RuleTests.check(new EmptyDynamicPropertyNameRule(), FILE, source)).hasSize(1);
        assertThat(RuleTests.check(new NullDynamicPropertySupplierRule(), FILE, source)).hasSize(1);
    }

    @Test
    public void separatesWorkerWritesFromReadsAndMocks() {
        PreemptiveTestRollbackRule rule = new PreemptiveTestRollbackRule();
        String write = TIMEOUT.formatted("write();");
        assertThat(RuleTests.check(rule, FILE, write)).hasSize(1);
        assertThat(RuleTests.check(rule, FILE, write.replace("@Test ", "@Test @Commit "))).isEmpty();
        assertThat(RuleTests.check(rule, FILE, write.replace("@Autowired", "@MockitoBean"))).isEmpty();
        assertThat(RuleTests.check(rule, FILE, write.replace("Preemptively", ""))).isEmpty();
        assertThat(RuleTests.check(rule, FILE, TIMEOUT.formatted("db.queryForObject(\"select 1\", Integer.class);")))
                .isEmpty();
        assertThat(RuleTests.check(rule, FILE, TIMEOUT.formatted("if (false) { write(); }"))).isEmpty();
    }

    @Test
    public void checksTestClientAndServerBoundary() {
        ServerTestRollbackRule rule = new ServerTestRollbackRule();
        String request = SERVER.formatted("client.exchange(\"/orders\", HttpMethod.PATCH, null, Void.class);");
        assertThat(RuleTests.check(rule, FILE, request)).hasSize(1);
        assertThat(RuleTests.check(rule, FILE, request.replace("PATCH", "GET"))).isEmpty();
        assertThat(RuleTests.check(rule, FILE, request.replace("@Autowired", "@MockBean"))).isEmpty();
        assertThat(RuleTests.check(rule, FILE, request.replace("@Transactional", ""))).isEmpty();
        assertThat(RuleTests.check(rule, FILE, request.replace("RANDOM_PORT", "MOCK"))).isEmpty();
        assertThat(RuleTests.check(rule, FILE, request.replace("/orders", "https://example.invalid/orders"))).isEmpty();
        assertThat(RuleTests.check(rule, FILE, request.replace("@Test ", "@Test @Rollback(false) "))).isEmpty();
    }

    @Test
    public void checksDeclaredTypeEvenWhenInstanceImplementsStartable() {
        InvalidContainerTypeRule rule = new InvalidContainerTypeRule();
        String valid = REDIS.formatted("");
        String invalid = valid.replace("GenericContainer<?> db", "org.testcontainers.containers.Container<?> db");
        assertThat(RuleTests.check(rule, FILE, invalid)).hasSize(1);
        assertThat(RuleTests.check(rule, FILE, valid)).isEmpty();
        assertThat(RuleTests.check(rule, FILE, invalid.replace("@Testcontainers", ""))).isEmpty();
        assertThat(RuleTests.check(rule, FILE, invalid.replace("@Container ", "@legacy.Container "))).isEmpty();
        assertThat(RuleTests.check(rule, FILE, valid.replace("GenericContainer<?> db", "ThirdPartyContainer db")))
                .isEmpty();
    }

    @Test
    public void respectsLazyPortLookupAndEarlierExplicitStart() {
        EarlyContainerPortRule rule = new EarlyContainerPortRule();
        String init = "static final int port = db.getFirstMappedPort();";
        assertThat(RuleTests.check(rule, FILE, REDIS.formatted(init))).hasSize(1);
        assertThat(RuleTests.check(rule, FILE, REDIS.formatted("static { db.start(); } " + init))).isEmpty();
        assertThat(RuleTests.check(rule, FILE, REDIS.formatted("static Supplier<Integer> port = db::getFirstMappedPort;")))
                .isEmpty();
        assertThat(RuleTests.check(rule, FILE, REDIS.formatted("static Supplier<Integer> port = () -> db.getMappedPort(6379);")))
                .isEmpty();
        assertThat(RuleTests.check(rule, FILE, REDIS.formatted("public int port() { return db.getMappedPort(6379); }")))
                .isEmpty();
        assertThat(RuleTests.check(rule, FILE, REDIS.formatted(init.replace("static ", "")))).isEmpty();
    }
}
