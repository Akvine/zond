package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.file;
import static ru.akvine.zond.rules.examples.RuleExample.method;

import java.util.List;
import java.util.Map;

public final class DataFlowAndMappings {
    private DataFlowAndMappings() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                method(323,
                        "int length()",
                        "String token = null; return token.length();", "String token = \"ok\"; return token.length();"),
                method(324,
                        "int length(@Nullable String value)",
                        "return value.length();", "return value == null ? 0 : value.length();"),
                change(325,
                        "class Labels { public int size(@NotNull String value) { return value.length(); } public int count() { return size(null); } }",
                        "size(null)", "size(\"test\")"),
                method(326,
                        "boolean ready(int n)",
                        "if (n < 5) { return false; } if (n >= 5) { return true; } return false;",
                        "if (n < 5) { return false; } if (n == 5) { return true; } return false;"),
                method(327,
                        "void apply()",
                        "String token = \"ok\"; if (token != null) { return; } flush();",
                        "String token = read(); if (token != null) { return; } flush();"),
                method(328, "int ratio(int n)", "int count = 0; return n / count;", "int count = 2; return n / count;"),
                method(329, "int last()", "int[] data = {7, 8}; return data[2];", "int[] data = {7, 8}; return data[1];"),
                method(330,
                        "String tag()",
                        "Optional<String> value = Optional.empty(); return value.get();",
                        "Optional<String> value = Optional.of(\"foo\"); return value.get();"),
                new RuleExample(331,
                        Map.of("src/main/resources/db/migration/V1__init.sql", "CREATE TABLE users (id BIGINT PRIMARY KEY);", "src/main/java/shop/User.java", "@Entity @Table(name=\"users\") class User { @Id Long id; @Column(nullable=false) String name; }"),
                        Map.of("src/main/resources/db/migration/V1__init.sql", "CREATE TABLE users (id BIGINT PRIMARY KEY, name TEXT NOT NULL);", "src/main/java/shop/User.java", "@Entity @Table(name=\"users\") class User { @Id Long id; @Column(nullable=false) String name; }")),
                new RuleExample(332,
                        Map.of("src/main/resources/db/migration/V1__init.sql", "CREATE TABLE users (id BIGINT PRIMARY KEY, name VARCHAR(255));", "src/main/java/shop/User.java", "@Entity @Table(name=\"users\") class User { @Id Long id; @Column(nullable=false) String name; }"),
                        Map.of("src/main/resources/db/migration/V1__init.sql", "CREATE TABLE users (id BIGINT PRIMARY KEY, name VARCHAR(255) NOT NULL);", "src/main/java/shop/User.java", "@Entity @Table(name=\"users\") class User { @Id Long id; @Column(nullable=false) String name; }")),
                change(333, """
                        @Entity @Table(name="users") class User { @Id Long id; @Column(nullable=false) String name; }
                        interface Users extends JpaRepository<User, Long> { List<User> findByNmae(String name); }
                        """,
                        "Nmae", "Name"),
                change(334, """
                        @Entity @Table(name="users") class User { @Id Long id; @Column(nullable=false) String name; }
                        interface Users extends JpaRepository<User, Long> { @Query("select u from User u where u.nme = :q") List<User> search(@Param("q") String name); }
                        """,
                        "u.nme", "u.name"),
                file(335,
                        "src/main/resources/db/migration/V2__order.sql",
                        "CREATE TABLE orders (id BIGINT NOT NULL, state TEXT);",
                        "CREATE TABLE orders (id BIGINT PRIMARY KEY, state TEXT);"),
                file(336,
                        "src/main/resources/db/migration/V2__order.sql",
                        "ALTER TABLE orders RENAME COLUMN code TO order_code;",
                        "ALTER TABLE orders ADD COLUMN order_code TEXT;"),
                file(337,
                        "src/main/resources/db/migration/V2__order.sql",
                        "CREATE INDEX ix_state ON orders(state);", "CREATE INDEX CONCURRENTLY ix_state ON orders(state);"),
                file(338,
                        "src/main/resources/db/changelog/db.changelog-master.xml",
                        """
                        <databaseChangeLog>
                        <changeSet id="one" author="shop"><sql>select 1</sql></changeSet>
                        <changeSet id="one" author="shop"><sql>select 2</sql></changeSet>
                        </databaseChangeLog>
                        """,
                        """
                        <databaseChangeLog>
                        <changeSet id="first" author="shop"><sql>select 1</sql></changeSet>
                        <changeSet id="one" author="shop"><sql>select 2</sql></changeSet>
                        </databaseChangeLog>
                        """),
                change(339, """
                        @RestController class Sample {
                            private InitialContext context;
                            @GetMapping("/test") public void handle(@RequestParam String text, HttpServletResponse response) throws Exception {
                                context.lookup(text);
                            }
                        }
                        """,
                        "context.lookup(text);", "context.lookup(\"java:comp/env/jdbc/orders\");"),
                change(340, """
                        @RestController class Sample {
                            private LdapTemplate ldap;
                            @GetMapping("/test") public void handle(@RequestParam String text, HttpServletResponse response) throws Exception {
                                ldap.search("base", "(name=" + text + ")", mapper);
                            }
                        }
                        """,
                        "ldap.search(\"base\", \"(name=\" + text + \")\", mapper);",
                        "ldap.search(\"base\", \"(name=\" + LdapEncoder.filterEncode(text) + \")\", mapper);"),
                change(341, """
                        @RestController class Sample {
                            private XPath xpath;
                            @GetMapping("/test") public void handle(@RequestParam String text, HttpServletResponse response) throws Exception {
                                xpath.evaluate("/catalog/" + text, document);
                            }
                        }
                        """,
                        "xpath.evaluate(\"/catalog/\" + text, document);", "xpath.evaluate(\"/catalog/item\", document);"),
                change(342,
                        "@RestController class Upload { @PostMapping public void upload(@RequestParam MultipartFile file) throws IOException { file.transferTo(destination); } }",
                        "file.transferTo(destination);",
                        "if (allowedTypes.contains(file.getContentType())) { file.transferTo(destination); }"),
                change(343, """
                        @Entity class User { Long id; String name; }
                        @RestController class Update { @PostMapping public void save(@RequestBody UserDto dto) { User user = new User(); BeanUtils.copyProperties(dto, user); saveUser(user); } }
                        """,
                        "BeanUtils.copyProperties(dto, user);", "user.name = dto.getName();"),
                file(344,
                        "src/test/java/shop/CartTest.java",
                        """
                        import org.junit.jupiter.api.Test;
                        class CartTest { @Test public void totals() { assertEquals(cart.total(), 10); } }
                        """,
                        """
                        import org.junit.jupiter.api.Test;
                        class CartTest { @Test public void totals() { assertEquals(10, cart.total()); } }
                        """),
                file(345,
                        "src/test/java/shop/CartTest.java",
                        """
                        import org.junit.jupiter.api.Test;
                        class CartTest { @Test public void totals() { try { cart.close(); } catch (IllegalStateException e) { assertEquals("empty", e.getMessage()); } } }
                        """,
                        """
                        import org.junit.jupiter.api.Test;
                        class CartTest { @Test public void totals() { assertThrows(IllegalStateException.class, () -> cart.close()); } }
                        """),
                file(346,
                        "src/test/java/shop/CartTest.java",
                        """
                        import org.junit.jupiter.api.Test;
                        class CartTest { @Test public void totals() { int total = cart.total(); verify(items).read(); } }
                        """,
                        """
                        import org.junit.jupiter.api.Test;
                        class CartTest { @Test public void totals() { int total = cart.total(); verify(items).read(); assertEquals(10, total); } }
                        """),
                file(347,
                        "src/test/java/shop/CartTest.java",
                        """
                        import org.junit.jupiter.api.Test;
                        class CartTest { @Test private void total() { assertTrue(cart.empty()); } }
                        """,
                        """
                        import org.junit.jupiter.api.Test;
                        class CartTest { @Test public void total() { assertTrue(cart.empty()); } }
                        """),
                file(348,
                        "src/test/java/shop/CartTest.java",
                        "class CartTest { private static int index; @Test public void a() { index++; assertEquals(1, index); } @Test public void b() { assertEquals(0, index); } }",
                        "class CartTest { private int index; @Test public void a() { index++; assertEquals(1, index); } @Test public void b() { assertEquals(0, index); } }"),
                method(349, "boolean odd(int n)", "return n % 2 == 1;", "return n % 2 != 0;"),
                method(350,
                        "void erase(List<Integer> codes, int code)",
                        "codes.remove(code);", "codes.remove(Integer.valueOf(code));"),
                method(351,
                        "String build()",
                        "return new StringBuilder('x').append(4).toString();",
                        "return new StringBuilder(\"x\").append(4).toString();"),
                change(352, """
                        class Parent { public Parent() { init(); } public void init() {} }
                        class Child extends Parent { @Override public void init() { items.clear(); } }
                        """,
                        "public Parent() { init(); }", "public Parent() {}"),
                method(353,
                        "void save(Map<List<String>, Integer> map, List<String> key)",
                        "map.put(key, 1); key.add(\"x\");", "map.put(List.copyOf(key), 1); key.add(\"x\");"),
                change(354,
                        "class Ticket implements Serializable { private int id; }",
                        "private int id;", "private static final long serialVersionUID = 1L; private int id;"),
                change(355, """
                        class Payload { int data; }
                        class Ticket implements Serializable { private Payload payload; }
                        """,
                        "private Payload", "private transient Payload"),
                change(356, """
                        class Price { int cents; @Override public boolean equals(Object obj) { return obj instanceof Price other && other.cents == cents; } @Override public int hashCode() { return cents; } }
                        class Quote extends Price { String currency; }
                        """,
                        "String currency;", "public int increment() { return cents + 1; }"),
                change(357, """
                        @Data class Card { String name; String address; int id; }
                        @Data class CardDto { String name; String address; int id; }
                        class CardMapper { public CardDto map(Card c) { CardDto dto = new CardDto(); dto.setName(c.getName()); dto.setId(c.getId()); return dto; } }
                        """,
                        "return dto;", "dto.setAddress(c.getAddress()); return dto;"));
    }
}
