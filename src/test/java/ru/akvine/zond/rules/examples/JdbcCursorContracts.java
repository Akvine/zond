package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.pair;

import java.util.List;
import java.util.Map;

public final class JdbcCursorContracts {
    private JdbcCursorContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(815, """
                        import java.sql.*;

                        class Inventory {
                            public int price(Connection connection) throws SQLException {
                                String sql = "select cents from product where id = 1";
                                try (Statement query = connection.createStatement();
                                     ResultSet rows = query.executeQuery(sql)) {
                                    return rows.getInt(1);
                                }
                            }
                        }
                        """,
                        "return rows.getInt(1);", "return rows.next() ? rows.getInt(1) : 0;"),
                change(816, """
                        import java.sql.*;

                        class Inventory {
                            public int price(Connection connection) throws SQLException {
                                String sql = "select cents from product where id = 1";
                                try (Statement query = connection.createStatement();
                                     ResultSet rows = query.executeQuery(sql)) {
                                    if (!rows.next()) {
                                        return 0;
                                    }
                                    query.executeUpdate("update product set viewed = true where id = 1");
                                    return rows.getInt(1);
                                }
                            }
                        }
                        """,
                        "query.executeUpdate(\"update product set viewed = true where id = 1\");", ""),
                change(817, """
                        import java.sql.ResultSet;
                        import java.sql.SQLException;
                        import org.springframework.jdbc.core.RowMapper;

                        class PriceMapper implements RowMapper<Integer> {
                            @Override
                            public Integer mapRow(ResultSet row, int index) throws SQLException {
                                row.next();
                                return row.getInt("cents");
                            }
                        }
                        """,
                        "row.next();", ""),
                pair(818, """
                        import java.sql.*;

                        class Inventory {
                            private void audit(int value) { System.out.println(value); }
                            public int price(Connection connection) throws SQLException {
                                String sql = "select cents, discount from product where id = 1";
                                try (Statement query = connection.createStatement();
                                     ResultSet rows = query.executeQuery(sql)) {
                                    if (!rows.next()) {
                                        return 0;
                                    }
                                    int discount = rows.getInt(2);
                                    int base = rows.getInt(1);
                                    audit(base);
                                    return rows.wasNull() ? 0 : discount;
                                }
                            }
                        }
                        """,
                        """
                        import java.sql.*;

                        class Inventory {
                            private void audit(int value) { System.out.println(value); }
                            public int price(Connection connection) throws SQLException {
                                String sql = "select cents, discount from product where id = 1";
                                try (Statement query = connection.createStatement();
                                     ResultSet rows = query.executeQuery(sql)) {
                                    if (!rows.next()) {
                                        return 0;
                                    }
                                    int discount = rows.getInt(2);
                                    boolean absent = rows.wasNull();
                                    audit(rows.getInt(1));
                                    return absent ? 0 : discount;
                                }
                            }
                        }
                        """),
                change(819, """
                        import java.sql.*;

                        class Inventory {
                            public int price(Connection connection) throws SQLException {
                                try (PreparedStatement query = connection.prepareStatement("select cents from product")) {
                                    try (ResultSet rows = query.executeQuery("select cents from product")) {
                                        return rows.next() ? rows.getInt(1) : 0;
                                    }
                                }
                            }
                        }
                        """,
                        "query.executeQuery(\"select cents from product\")", "query.executeQuery()"),
                change(820, """
                        import java.sql.*;

                        class Inventory {
                            public int price(Connection connection) throws SQLException {
                                connection.setAutoCommit(true);
                                Savepoint checkpoint = connection.setSavepoint();
                                try (Statement query = connection.createStatement()) {
                                    int count = query.executeUpdate("update product set cents = 99 where cents < 99");
                                    connection.commit();
                                    return count;
                                } catch (SQLException failure) {
                                    connection.rollback(checkpoint);
                                    throw failure;
                                }
                            }
                        }
                        """,
                        "setAutoCommit(true)", "setAutoCommit(false)"),
                change(821, """
                        import java.sql.*;

                        class Inventory {
                            public int price(Connection connection) throws SQLException {
                                try (PreparedStatement query = connection.prepareStatement("select cents from product")) {
                                    query.setQueryTimeout(-5);
                                    try (ResultSet rows = query.executeQuery()) {
                                        return rows.next() ? rows.getInt(1) : 0;
                                    }
                                }
                            }
                        }
                        """,
                        "setQueryTimeout(-5)", "setQueryTimeout(5)"),
                change(822, """
                        import java.sql.*;

                        class Billing {
                            public int balance(Connection connection, int account) throws SQLException {
                                try (CallableStatement call = connection.prepareCall("{call account_balance(?, ?)}")) {
                                    call.setInt(0, account);
                                    call.registerOutParameter(2, Types.INTEGER);
                                    call.execute();
                                    return call.getInt(2);
                                }
                            }
                        }
                        """,
                        "setInt(0", "setInt(1"),
                pair(823, """
                        import java.sql.*;

                        class Billing {
                            public int balance(Connection connection, int account) throws SQLException {
                                try (CallableStatement call = connection.prepareCall("{? = call balance_for(?)}")) {
                                    call.setInt(2, account);
                                    call.execute();
                                    return call.getInt(1);
                                }
                            }
                        }
                        """,
                        """
                        import java.sql.*;

                        class Billing {
                            public int balance(Connection connection, int account) throws SQLException {
                                try (CallableStatement call = connection.prepareCall("{? = call balance_for(?)}")) {
                                    call.registerOutParameter(1, Types.INTEGER);
                                    call.setInt(2, account);
                                    call.execute();
                                    return call.getInt(1);
                                }
                            }
                        }
                        """),
                pair(824, """
                        import java.sql.*;

                        class Billing {
                            public int balance(Connection connection, int account) throws SQLException {
                                try (CallableStatement call = connection.prepareCall("{call account_balance(?, ?)}")) {
                                    call.setInt(1, account);
                                    call.registerOutParameter(2, Types.INTEGER);
                                    return call.getInt(2);
                                }
                            }
                        }
                        """,
                        """
                        import java.sql.*;

                        class Billing {
                            public int balance(Connection connection, int account) throws SQLException {
                                try (CallableStatement call = connection.prepareCall("{call account_balance(?, ?)}")) {
                                    call.setInt(1, account);
                                    call.registerOutParameter(2, Types.INTEGER);
                                    call.execute();
                                    return call.getInt(2);
                                }
                            }
                        }
                        """),
                new RuleExample(825,
                        Map.of("src/main/java/Billing.java", """
                        import java.sql.*;

                        class Billing {
                            public int balance(Connection connection, int account) throws SQLException {
                                try (CallableStatement call = connection.prepareCall("{call account_balance(?, ?)}")) {
                                    call.setInt(1, account);
                                    call.registerOutParameter(1, Types.INTEGER);
                                    call.execute();
                                    return call.getInt(2);
                                }
                            }
                        }
                        """, "src/main/resources/db/migration/V1__routines.sql", """
                        CREATE PROCEDURE account_balance(IN account_id int, OUT balance int)
                        LANGUAGE plpgsql AS $$ BEGIN SELECT amount INTO balance FROM accounts WHERE id=account_id; END $$;
                        """),
                        Map.of("src/main/java/Billing.java", """
                        import java.sql.*;

                        class Billing {
                            public int balance(Connection connection, int account) throws SQLException {
                                try (CallableStatement call = connection.prepareCall("{call account_balance(?, ?)}")) {
                                    call.setInt(1, account);
                                    call.registerOutParameter(2, Types.INTEGER);
                                    call.execute();
                                    return call.getInt(2);
                                }
                            }
                        }
                        """, "src/main/resources/db/migration/V1__routines.sql", """
                        CREATE PROCEDURE account_balance(IN account_id int, OUT balance int)
                        LANGUAGE plpgsql AS $$ BEGIN SELECT amount INTO balance FROM accounts WHERE id=account_id; END $$;
                        """)),
                new RuleExample(826,
                        Map.of("src/main/java/Billing.java", """
                        import java.sql.*;

                        class Billing {
                            public int balance(Connection connection, int account) throws SQLException {
                                try (CallableStatement call = connection.prepareCall("{call next_number(?)}")) {
                                    call.registerOutParameter(1, Types.INTEGER);
                                    call.setInt(1, account);
                                    call.execute();
                                    call.execute();
                                    return call.getInt(1);
                                }
                            }
                        }
                        """, "src/main/resources/db/migration/V1__routines.sql", """
                        CREATE PROCEDURE next_number(INOUT counter int)
                        LANGUAGE plpgsql AS $$ BEGIN counter := counter + 1; END $$;
                        """),
                        Map.of("src/main/java/Billing.java", """
                        import java.sql.*;

                        class Billing {
                            public int balance(Connection connection, int account) throws SQLException {
                                try (CallableStatement call = connection.prepareCall("{call next_number(?)}")) {
                                    call.registerOutParameter(1, Types.INTEGER);
                                    call.setInt(1, account);
                                    call.execute();
                                    call.setInt(1, account);
                                    call.execute();
                                    return call.getInt(1);
                                }
                            }
                        }
                        """, "src/main/resources/db/migration/V1__routines.sql", """
                        CREATE PROCEDURE next_number(INOUT counter int)
                        LANGUAGE plpgsql AS $$ BEGIN counter := counter + 1; END $$;
                        """)));
    }
}
