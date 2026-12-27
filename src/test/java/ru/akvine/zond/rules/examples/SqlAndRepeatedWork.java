package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.file;
import static ru.akvine.zond.rules.examples.RuleExample.method;

import java.util.List;
import java.util.Map;

public final class SqlAndRepeatedWork {
    private SqlAndRepeatedWork() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                file(708,
                        "src/main/resources/db/migration/V2__order.sql",
                        "CREATE TABLE orders (id BIGINT, id INT);", "CREATE TABLE orders (id BIGINT, total INT);"),
                new RuleExample(709,
                        Map.of("src/main/resources/db/migration/V1__init.sql", "CREATE TABLE orders (id BIGINT PRIMARY KEY, title VARCHAR(80) NOT NULL, cost DECIMAL(19,2));", "src/main/resources/db/migration/V1__invoice.sql", "CREATE TABLE invoice (id BIGINT PRIMARY KEY);"),
                        Map.of("src/main/resources/db/migration/V1__init.sql", "CREATE TABLE orders (id BIGINT PRIMARY KEY, title VARCHAR(80) NOT NULL, cost DECIMAL(19,2));", "src/main/resources/db/migration/V2__invoice.sql", "CREATE TABLE invoice (id BIGINT PRIMARY KEY);")),
                change(710, """
                        import org.springframework.jdbc.core.JdbcTemplate;
                        class Dao {
                            private JdbcTemplate jdbc;
                            public void run() { jdbc.update("update orders set title = ? where id = ?", "book"); }
                        }
                        """,
                        "jdbc.update(\"update orders set title = ? where id = ?\", \"book\");",
                        "jdbc.update(\"update orders set title = ? where id = ?\", \"book\", 10);"),
                file(711,
                        "src/main/resources/db/migration/V2__order.sql",
                        "INSERT INTO orders(id, title) VALUES (1);", "INSERT INTO orders(id, title) VALUES (1, 'book');"),
                file(712,
                        "src/main/resources/db/migration/V2__order.sql",
                        "DELETE FROM orders WHERE title = NULL;", "DELETE FROM orders WHERE title IS NULL;"),
                change(713, """
                        import org.springframework.jdbc.core.JdbcTemplate;
                        class Dao {
                            private JdbcTemplate jdbc;
                            public void run() { jdbc.update("select title from orders"); }
                        }
                        """,
                        "jdbc.update(\"select title from orders\");",
                        "jdbc.queryForList(\"select title from orders\", String.class);"),
                change(714, """
                        package shop;
                        record Summary(long id, String title) {}
                        interface OrderRepository extends JpaRepository<Order, Long> {
                            @Query("select new shop.Summary(o.id) from Order o") List<Summary> rows();
                        }
                        """,
                        "Summary(o.id)", "Summary(o.id, o.title)"),
                file(715,
                        "src/main/resources/db/migration/V2__order.sql",
                        """
                        CREATE TABLE orders (id BIGINT PRIMARY KEY, title VARCHAR(80) NOT NULL, cost DECIMAL(19,2));
                        ALTER TABLE orders RENAME TO purchases;
                        DELETE FROM orders WHERE id = 4;
                        """,
                        """
                        CREATE TABLE orders (id BIGINT PRIMARY KEY, title VARCHAR(80) NOT NULL, cost DECIMAL(19,2));
                        ALTER TABLE orders RENAME TO purchases;
                        DELETE FROM purchases WHERE id = 4;
                        """),
                file(716,
                        "src/main/resources/mapper/Orders.xml",
                        """
                        <mapper namespace="shop.Orders">
                          <delete id="remove">DELETE FROM orders <where><if test="id != null">id = #{id}</if></where></delete>
                        </mapper>
                        """,
                        """
                        <mapper namespace="shop.Orders">
                          <delete id="remove">DELETE FROM orders WHERE id = #{id}</delete>
                        </mapper>
                        """),
                file(717,
                        "src/main/resources/db/migration/V2__order.sql",
                        """
                        CREATE TABLE orders (id BIGINT PRIMARY KEY, title VARCHAR(80) NOT NULL, cost DECIMAL(19,2));
                        CREATE INDEX ix_order ON orders(title);
                        CREATE INDEX ix_name ON orders(title);
                        """,
                        """
                        CREATE TABLE orders (id BIGINT PRIMARY KEY, title VARCHAR(80) NOT NULL, cost DECIMAL(19,2));
                        CREATE INDEX ix_name ON orders(title);
                        """),
                file(718,
                        "src/main/resources/db/migration/V2__order.sql",
                        """
                        CREATE TABLE orders (id BIGINT PRIMARY KEY, title VARCHAR(80) NOT NULL, cost DECIMAL(19,2));
                        CREATE TABLE lines (order_id BIGINT NOT NULL, FOREIGN KEY(order_id) REFERENCES orders(id) ON DELETE SET NULL);
                        """,
                        """
                        CREATE TABLE orders (id BIGINT PRIMARY KEY, title VARCHAR(80) NOT NULL, cost DECIMAL(19,2));
                        CREATE TABLE lines (order_id BIGINT, FOREIGN KEY(order_id) REFERENCES orders(id) ON DELETE SET NULL);
                        """),
                method(719,
                        "void display(List<String> codes)",
                        "for (String code : codes) { show(code, Collections.frequency(codes, code)); }",
                        """
                        Map<String, Long> counts = codes.stream().collect(Collectors.groupingBy(code -> code, Collectors.counting()));
                        for (String code : codes) { show(code, counts.get(code)); }
                        """),
                method(720,
                        "void read(String value)",
                        "for (int i = 0; i < value.length(); i++) { accept(value.toCharArray()[i]); }",
                        "for (int i = 0; i < value.length(); i++) { accept(value.charAt(i)); }"),
                method(721,
                        "int[] expand(int size)",
                        "int[] rows = new int[0]; for (int i = 0; i < size; i++) { rows = java.util.Arrays.copyOf(rows, rows.length + 1); rows[i] = i; } return rows;",
                        "int[] rows = new int[size]; for (int i = 0; i < size; i++) { rows[i] = i; } return rows;"),
                method(722,
                        "String reverse(String line)",
                        "StringBuilder buf = new StringBuilder(); for (int i = 0; i < line.length(); i++) { buf.insert(0, line.charAt(i)); } return buf.toString();",
                        "return new StringBuilder(line).reverse().toString();"),
                method(723,
                        "void filter(List<String> tags, List<String> rows)",
                        "for (String row : rows) { if (new HashSet<>(tags).contains(row)) { show(row); } }",
                        "Set<String> unique = new HashSet<>(tags); for (String row : rows) { if (unique.contains(row)) { show(row); } }"),
                change(724, """
                        import org.springframework.jdbc.core.JdbcTemplate;
                        class Dao {
                            private JdbcTemplate jdbc;
                            public void run() { jdbc.queryForObject("select id, title from orders where id = 3", Long.class); }
                        }
                        """,
                        "jdbc.queryForObject(\"select id, title from orders where id = 3\", Long.class);",
                        "jdbc.queryForObject(\"select id from orders where id = 3\", Long.class);"),
                change(725, """
                        import org.springframework.jdbc.core.JdbcTemplate;
                        class Dao {
                            private JdbcTemplate jdbc;
                            public void run() { jdbc.query("select id, title from orders", (rs, row) -> rs.getString(3)); }
                        }
                        """,
                        "jdbc.query(\"select id, title from orders\", (rs, row) -> rs.getString(3));",
                        "jdbc.query(\"select id, title from orders\", (rs, row) -> rs.getString(2));"),
                change(726, """
                        import org.springframework.jdbc.core.JdbcTemplate;
                        class Dao {
                            private JdbcTemplate jdbc;
                            public void run() { jdbc.query("select id, title from orders", (rs, row) -> rs.getString("name")); }
                        }
                        """,
                        "jdbc.query(\"select id, title from orders\", (rs, row) -> rs.getString(\"name\"));",
                        "jdbc.query(\"select id, title from orders\", (rs, row) -> rs.getString(\"title\"));"),
                change(727, """
                        import org.springframework.jdbc.core.JdbcTemplate;
                        class Dao { public long sum(JdbcTemplate jdbc) { return jdbc.queryForObject("select sum(cost) from orders", Long.class); } }
                        """,
                        "sum(cost)", "coalesce(sum(cost), 0)"),
                change(728, """
                        import org.springframework.jdbc.core.JdbcTemplate;
                        class Reader { private JdbcTemplate jdbc; public void show() { jdbc.query("select id, title from orders", new BeanPropertyRowMapper<>(OrderDto.class)); } }
                        class OrderDto { private String title; public OrderDto(String title) { this.title = title; } }
                        """,
                        "private String title;",
                        "private String title; public OrderDto() {} public void setTitle(String value) { title = value; }"),
                new RuleExample(729,
                        Map.of("src/main/resources/db/migration/V1__init.sql", "CREATE TABLE orders (id BIGINT PRIMARY KEY, title VARCHAR(80) NOT NULL, cost DECIMAL(19,2));", "src/main/java/shop/Dao.java", """
                        import org.springframework.jdbc.core.JdbcTemplate;
                        class Dao {
                            private JdbcTemplate jdbc;
                            public void run() { jdbc.query("select id, title, cost from orders", (rs, row) -> rs.getDate("id")); }
                        }
                        """),
                        Map.of("src/main/resources/db/migration/V1__init.sql", "CREATE TABLE orders (id BIGINT PRIMARY KEY, title VARCHAR(80) NOT NULL, cost DECIMAL(19,2));", "src/main/java/shop/Dao.java", """
                        import org.springframework.jdbc.core.JdbcTemplate;
                        class Dao {
                            private JdbcTemplate jdbc;
                            public void run() { jdbc.query("select id, title, cost from orders", (rs, row) -> rs.getLong("id")); }
                        }
                        """)),
                new RuleExample(730,
                        Map.of("src/main/resources/db/migration/V1__init.sql", "CREATE TABLE orders (id BIGINT PRIMARY KEY, title VARCHAR(80) NOT NULL, cost DECIMAL(19,2));", "src/main/java/shop/Dao.java", """
                        import org.springframework.jdbc.core.JdbcTemplate;
                        class Dao {
                            private JdbcTemplate jdbc;
                            public void run() { jdbc.query("select id, title, cost from orders", (rs, row) -> rs.getInt("cost")); }
                        }
                        """),
                        Map.of("src/main/resources/db/migration/V1__init.sql", "CREATE TABLE orders (id BIGINT PRIMARY KEY, title VARCHAR(80) NOT NULL, cost DECIMAL(19,2));", "src/main/java/shop/Dao.java", """
                        import org.springframework.jdbc.core.JdbcTemplate;
                        class Dao {
                            private JdbcTemplate jdbc;
                            public void run() { jdbc.query("select id, title, cost from orders", (rs, row) -> rs.getBigDecimal("cost")); }
                        }
                        """)),
                method(731,
                        "void insert(JdbcTemplate jdbc)",
                        "jdbc.batchUpdate(\"insert into orders(id) values (?)\", List.<Object[]>of());",
                        "jdbc.batchUpdate(\"insert into orders(id) values (?)\", List.<Object[]>of(new Object[]{3}));"),
                change(732, """
                        class Limits {
                            public double parse(String text) {
                                double rate = Double.parseDouble(text);
                                if (rate < 0 || rate > 1) { throw new IllegalArgumentException(); }
                                return rate;
                            }
                        }
                        """,
                        "rate < 0", "!Double.isFinite(rate) || rate < 0"));
    }
}
