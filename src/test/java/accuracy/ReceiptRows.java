package accuracy;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ParameterizedPreparedStatementSetter;

/** Источник одновременно передаётся правилам и выполняется на H2. */
public final class ReceiptRows {
    private static final String INSERT = "insert into receipt (id, total) values (?, ?)";
    private final JdbcTemplate template;

    public ReceiptRows(JdbcTemplate template) {
        this.template = template;
    }

    public int[] missingTotal() {
        return template.batchUpdate(INSERT, new BatchPreparedStatementSetter() {
            @Override
            public int getBatchSize() {
                return 2;
            }

            @Override
            public void setValues(PreparedStatement receipt, int offset) throws SQLException {
                receipt.setInt(1, offset + 1);
            }
        });
    }

    public int[] noRows() {
        BatchPreparedStatementSetter rows = new BatchPreparedStatementSetter() {
            @Override
            public int getBatchSize() {
                return 1 - 1;
            }

            @Override
            public void setValues(PreparedStatement receipt, int offset) throws SQLException {
                receipt.setInt(7, offset);
            }
        };
        return template.batchUpdate(INSERT, rows);
    }

    public int[][] totals() {
        return template.batchUpdate(INSERT, List.of(10, 20), 8, new ParameterizedPreparedStatementSetter<Integer>() {
            @Override
            public void setValues(PreparedStatement receipt, Integer amount) throws SQLException {
                receipt.setInt(1, amount / 10);
                receipt.setInt(2, amount);
            }
        });
    }

    public int[][] shiftedIndex() {
        return template.batchUpdate(INSERT, List.of(3), 5, new ParameterizedPreparedStatementSetter<Integer>() {
            @Override
            public void setValues(PreparedStatement receipt, Integer amount) throws SQLException {
                receipt.setInt(0, amount);
                receipt.setInt(1, amount);
            }
        });
    }

    public void repeatedAmount() {
        template.batchUpdate(INSERT, List.of(8, 15), 20, (statement, amount) -> {
            statement.setInt(1, amount);
            if (amount < 10) {
                statement.setInt(2, 20 * amount);
            }
        });
    }

    public void sharedFixedAmount() {
        template.batchUpdate(INSERT, new BatchPreparedStatementSetter() {
            @Override
            public int getBatchSize() {
                return 2;
            }

            @Override
            public void setValues(PreparedStatement receipt, int offset) throws SQLException {
                receipt.setInt(1, offset + 1);
                if (offset == 0) {
                    receipt.setInt(2, 30);
                }
            }
        });
    }

    public void incompleteFirst() {
        template.batchUpdate(INSERT, List.of(4, 8), 20, (statement, amount) -> {
            if (amount == 4) {
                statement.setInt(1, amount);
            } else {
                statement.setInt(1, amount);
                statement.setInt(2, amount * 20);
            }
        });
    }

    public void repeatedOffset() {
        template.batchUpdate(INSERT, new BatchPreparedStatementSetter() {
            @Override
            public int getBatchSize() {
                return 3;
            }

            @Override
            public void setValues(PreparedStatement receipt, int offset) throws SQLException {
                receipt.setInt(1, offset + 1);
                int price = (offset + 2) * 15;
                if (offset != 2) {
                    receipt.setInt(2, price);
                }
            }
        });
    }

    public void clearBeforeLaterRow() {
        template.batchUpdate(INSERT, List.of(1, 2), 5, (s, row) -> {
            if (row > 1) {
                s.clearParameters();
            } else {
                s.setInt(2, 20);
            }
            s.setInt(1, row);
        });
    }
}
