package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.file;

import java.util.List;

public final class SpringTestContracts {
    private SpringTestContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                file(1259,
                        "src/test/java/RedisTest.java",
                        """
                        @SpringBootTest public class RedisTest {
                            @DynamicPropertySource
                            public void props(DynamicPropertyRegistry properties) { properties.add("cache.port", redis::getFirstMappedPort); }
                        }
                        """,
                        """
                        @SpringBootTest public class RedisTest {
                            @DynamicPropertySource
                            public static void props(DynamicPropertyRegistry properties) { properties.add("cache.port", redis::getFirstMappedPort); }
                        }
                        """),
                file(1260,
                        "src/test/java/RedisTest.java",
                        """
                        @SpringBootTest public class RedisTest {
                            @DynamicPropertySource
                            public static void props(DynamicPropertyRegistry properties, Integer port) { properties.add("cache.port", redis::getFirstMappedPort); }
                        }
                        """,
                        """
                        @SpringBootTest public class RedisTest {
                            @DynamicPropertySource
                            public static void props(DynamicPropertyRegistry properties) { properties.add("cache.port", redis::getFirstMappedPort); }
                        }
                        """),
                file(1261,
                        "src/test/java/RedisTest.java",
                        """
                        @SpringBootTest public class RedisTest {
                            @DynamicPropertySource
                            public static void props(DynamicPropertyRegistry properties) { properties.add(" ", redis::getFirstMappedPort); }
                        }
                        """,
                        """
                        @SpringBootTest public class RedisTest {
                            @DynamicPropertySource
                            public static void props(DynamicPropertyRegistry properties) { properties.add("cache.port", redis::getFirstMappedPort); }
                        }
                        """),
                file(1262,
                        "src/test/java/RedisTest.java",
                        """
                        @SpringBootTest public class RedisTest {
                            @DynamicPropertySource
                            public static void props(DynamicPropertyRegistry properties) { properties.add("cache.port", null); }
                        }
                        """,
                        """
                        @SpringBootTest public class RedisTest {
                            @DynamicPropertySource
                            public static void props(DynamicPropertyRegistry properties) { properties.add("cache.port", redis::getFirstMappedPort); }
                        }
                        """),
                file(1263,
                        "src/test/java/OrderTest.java",
                        """
                        import static org.junit.jupiter.api.Assertions.*;
                        import org.springframework.jdbc.core.JdbcTemplate;
                        @SpringBootTest
                        public class OrderTest {
                            @Autowired JdbcTemplate db;
                            @Test @Transactional
                            public void add() {
                                assertTimeoutPreemptively(Duration.ofSeconds(2), () -> { db.update("delete from orders"); });
                            }
                        }
                        """,
                        """
                        import static org.junit.jupiter.api.Assertions.*;
                        import org.springframework.jdbc.core.JdbcTemplate;
                        @SpringBootTest
                        public class OrderTest {
                            @Autowired JdbcTemplate db;
                            @Test @Transactional
                            public void add() {
                                assertTimeout(Duration.ofSeconds(2), () -> { db.update("delete from orders"); });
                            }
                        }
                        """),
                file(1264,
                        "src/test/java/OrderTest.java",
                        """
                        import org.springframework.boot.test.web.client.TestRestTemplate;
                        @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
                        public class OrderTest {
                            @Autowired TestRestTemplate server;
                            @Test @Transactional
                            public void add() { server.postForEntity("/orders", null, Void.class); }
                        }
                        """,
                        """
                        import org.springframework.boot.test.web.client.TestRestTemplate;
                        @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
                        public class OrderTest {
                            @Autowired TestRestTemplate server;
                            @Test @Transactional
                            public void add() { server.getForEntity("/orders", Void.class); }
                        }
                        """),
                file(1265,
                        "src/test/java/RedisTest.java",
                        """
                        import org.testcontainers.junit.jupiter.*;
                        import org.testcontainers.containers.GenericContainer;
                        @Testcontainers
                        public class RedisTest {
                            @Container static final Object db = new GenericContainer<>("redis:7");
                        }
                        """,
                        """
                        import org.testcontainers.junit.jupiter.*;
                        import org.testcontainers.containers.GenericContainer;
                        @Testcontainers
                        public class RedisTest {
                            @Container static final GenericContainer<?> db = new GenericContainer<>("redis:7");
                        }
                        """),
                file(1266,
                        "src/test/java/RedisTest.java",
                        """
                        import org.testcontainers.junit.jupiter.*;
                        import org.testcontainers.containers.GenericContainer;
                        @Testcontainers
                        public class RedisTest {
                            @Container static final GenericContainer<?> db = new GenericContainer<>("redis:7").withExposedPorts(6379);
                            static final int port = db.getMappedPort(6379);
                        }
                        """,
                        """
                        import org.testcontainers.junit.jupiter.*;
                        import org.testcontainers.containers.GenericContainer;
                        @Testcontainers
                        public class RedisTest {
                            @Container static final GenericContainer<?> db = new GenericContainer<>("redis:7").withExposedPorts(6379);
                            static final java.util.function.Supplier<Integer> port = () -> db.getMappedPort(6379);
                        }
                        """));
    }
}
