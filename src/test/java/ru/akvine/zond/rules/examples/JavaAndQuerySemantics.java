package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.file;
import static ru.akvine.zond.rules.examples.RuleExample.members;
import static ru.akvine.zond.rules.examples.RuleExample.method;

import java.util.List;

public final class JavaAndQuerySemantics {
    private JavaAndQuerySemantics() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(261, "interface Defaults { int PAGE_SIZE = 50; }", "int PAGE_SIZE = 50;", "int pageSize();"),
                change(262,
                        "final class Numbers { public static int twice(int n) { return n * 2; } }",
                        "class Numbers {", "class Numbers { private Numbers() {}"),
                change(263,
                        "class Timer { public long elapsed() { long start = System.currentTimeMillis(); run(); return System.currentTimeMillis() - start; } }",
                        "currentTimeMillis", "nanoTime"),
                file(264,
                        "src/test/java/shop/CartTest.java",
                        "class CartTest { @Mock private Cart cart; @Test public void totals() { check(sale()); } }",
                        "class CartTest { @Mock private Cart cart; @Test public void totals() { sale(cart); verify(cart).clear(); } }"),
                file(265,
                        "src/test/java/shop/CartTest.java",
                        "@SpringBootTest class CartTest { @Test public void sum() { assertEquals(2, sum(1,1)); } }",
                        "@SpringBootTest class CartTest { @Autowired private Cart cart; @Test public void sum() { assertEquals(2, cart.sum(1,1)); } }"),
                file(266,
                        "src/test/java/shop/CartTest.java",
                        """
                        import org.junit.jupiter.api.Test;
                        class CartTest { @Test public void totals() { assertEquals(10, 10); } }
                        """,
                        """
                        import org.junit.jupiter.api.Test;
                        class CartTest { @Test public void totals() { assertEquals(10, cart.total()); } }
                        """),
                method(267,
                        "void save(byte[] packet)",
                        "log.info(\"packet={}\", Arrays.toString(packet));",
                        "log.info(\"packet length={}\", packet.length);"),
                change(268,
                        "interface Users extends JpaRepository<User, Long> { @Query(\"delete from User u where u.retired=true\") int purge(); }",
                        "@Query", "@Modifying @Query"),
                change(269,
                        "interface Users extends JpaRepository<User, Long> { @Query(\"select u from User u where u.city=:city\") List<User> byCity(@Param(\"town\") String name); }",
                        "\"town\"", "\"city\""),
                change(270, """
                        @Entity class User { @OneToMany List<Order> orders; }
                        interface Users extends JpaRepository<User, Long> { @Query("select u from User u join fetch u.orders") Page<User> all(Pageable page); }
                        """,
                        "join fetch", "join"),
                change(271,
                        "interface Users extends JpaRepository<User, Long> { @Query(value=\"SELECT id FROM users\", nativeQuery=true) Page<Long> ids(Pageable page); }",
                        "nativeQuery=true", "nativeQuery=true, countQuery=\"SELECT COUNT(*) FROM users\""),
                method(272,
                        "List<User> all(JdbcTemplate jdbc)",
                        "return jdbc.query(\"select * from users\", mapper);",
                        "return jdbc.query(\"select id, name from users\", mapper);"),
                method(273,
                        "User one(TypedQuery<User> query)",
                        "return query.getSingleResult();",
                        "try { return query.getSingleResult(); } catch (NoResultException e) { return null; }"),
                method(274,
                        "void transfer(Connection connection) throws SQLException",
                        "connection.setAutoCommit(false); write(connection); connection.commit();",
                        "connection.setAutoCommit(false); try { write(connection); connection.commit(); } catch (SQLException e) { connection.rollback(); throw e; }"),
                members(275, "@NotBlank private Integer count;", "@NotNull private Integer count;"),
                change(276,
                        "@Service class Users { public void create(@NotBlank String email) { send(email); } }",
                        "@Service", "@Validated @Service"),
                change(277, """
                        class Address { @NotBlank String city; }
                        class OrderDto { private Address shipping; }
                        @RestController class Checkout { @PostMapping public void add(@Valid @RequestBody OrderDto dto) {} }
                        """,
                        "private Address", "@Valid private Address"),
                change(278,
                        "interface Users extends JpaRepository<User, Long> { List<User> findByIdIn(List<Long> ids); }",
                        "List<Long>", "Collection<Long>"),
                method(279,
                        "boolean empty(String line)",
                        "return line == null && line.isEmpty();", "return line == null || line.isEmpty();"),
                method(280,
                        "boolean exists(Set<Long> ids, Integer key)",
                        "return ids.contains(key);", "return ids.contains(key.longValue());"),
                method(281,
                        "void check(int n)",
                        "if (n < 0) { new IllegalArgumentException(\"negative\"); }",
                        "if (n < 0) { throw new IllegalArgumentException(\"negative\"); }"),
                method(282,
                        "String tag(String id, int count)",
                        "return String.format(\"%s=%d\", id);", "return String.format(\"%s=%d\", id, count);"),
                method(283,
                        "int fee(int n)",
                        "if (n == 1) { return 7; } else if (n == 1) { return 5; } return 0;",
                        "if (n == 1) { return 7; } else if (n == 2) { return 5; } return 0;"),
                method(284,
                        "boolean contains(String path)",
                        "return path.indexOf(\"api\") > 0;", "return path.indexOf(\"api\") >= 0;"),
                method(285, "boolean applies(int x, int y)", "return x >= 5 & y < 9;", "return x >= 5 && y < 9;"),
                method(286, "int seconds(long duration)", "return (int) duration;", "return Math.toIntExact(duration);"),
                members(287,
                        "public static final List<String> STATES = new ArrayList<>();",
                        "public static final List<String> STATES = List.of(\"OPEN\");"),
                method(288, "boolean expired(List<Row> rows)", "return rows.size() == 0;", "return rows.isEmpty();"),
                members(289, "private List records;", "private List<Invoice> records;"));
    }
}
