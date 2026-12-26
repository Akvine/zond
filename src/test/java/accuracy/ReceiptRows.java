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
}
