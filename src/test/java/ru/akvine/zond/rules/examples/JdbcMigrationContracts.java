package ru.akvine.zond.rules.examples;


import java.util.List;
import java.util.Map;

public final class JdbcMigrationContracts {
    private JdbcMigrationContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                new RuleExample(1279,
                        Map.of("src/main/java/shop/Receipts.java", """
                        import java.sql.*;
                        class Receipts {
                            public void add(Connection connection) throws SQLException {
                                try (PreparedStatement ps = connection.prepareStatement("insert into receipt (id, amount) values (?, ?)")) {
                                    ps.setLong(1, 10L);
                                    ps.setInt(2, 20);
                                    ps.addBatch();
                                    ps.setInt(2, 30);
                                    ps.addBatch();
                                    ps.executeBatch();
                                }
                            }
                        }
                        """, "src/main/resources/db/migration/V1__receipt.sql", "create table receipt(id bigint primary key, amount int);"),
                        Map.of("src/main/java/shop/Receipts.java", """
                        import java.sql.*;
                        class Receipts {
                            public void add(Connection connection) throws SQLException {
                                try (PreparedStatement ps = connection.prepareStatement("insert into receipt (id, amount) values (?, ?)")) {
                                    ps.setLong(1, 10L);
                                    ps.setInt(2, 20);
                                    ps.addBatch();
                                    ps.setLong(1, 11L);
                                    ps.setInt(2, 30);
                                    ps.addBatch();
                                    ps.executeBatch();
                                }
                            }
                        }
                        """, "src/main/resources/db/migration/V1__receipt.sql", "create table receipt(id bigint primary key, amount int);")));
    }
}
