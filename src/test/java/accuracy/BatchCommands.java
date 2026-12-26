package accuracy;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Одни и те же методы выполняются на H2 и анализируются Zond. */
public final class BatchCommands {
    private static final String INSERT = "insert into receipt (id, total) values (?, ?)";
    private static final String UPDATE = "update receipt set total=:total where id in (:ids)";
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;

    public BatchCommands(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
    }

    public void missingFirstValue() {
        jdbc.batchUpdate(INSERT, List.of(
                new Object[] {1},
                new Object[] {2, 40}));
    }

    public void incompleteLaterRow() {
        List<Object[]> rows = new ArrayList<>();
        rows.add(new Object[] {1, 25});
        rows.add(new Object[] {2});
        jdbc.batchUpdate(INSERT, rows);
    }

    public void completeRows() {
        jdbc.batchUpdate(INSERT, List.of(
                new Object[] {1, 25},
                new Object[] {2, 40},
                new Object[] {3, 60}));
    }

    public void missingNamedValue() {
        SqlParameterSource[] rows = {
                new MapSqlParameterSource("id", 1).addValue("total", 25),
                new MapSqlParameterSource("id", 2).addValue("sum", 40)
        };
        named.batchUpdate("insert into receipt (id, total) values (:{id}, :total)", rows);
    }

    public void excessNamedKeysAreAllowed() {
        named.batchUpdate("insert into receipt (id, total) values (:{id}, :total)", new SqlParameterSource[] {
                new MapSqlParameterSource("id", 4).addValue("total", 42).addValue("label", "other")});
    }

    public void shorterListInSecondUpdate() {
        named.batchUpdate(UPDATE, new SqlParameterSource[] {
                new MapSqlParameterSource(Map.of("total", 111, "ids", List.of(1, 2))),
                new MapSqlParameterSource(Map.of("total", 222, "ids", List.of(3)))});
    }

    public void longerListInSecondUpdate() {
        named.batchUpdate(UPDATE, new SqlParameterSource[] {
                new MapSqlParameterSource(Map.of("total", 111, "ids", List.of(1))),
                new MapSqlParameterSource(Map.of("total", 222, "ids", List.of(2, 3)))});
    }

    public void stableListWidth() {
        named.batchUpdate(UPDATE, new SqlParameterSource[] {
                new MapSqlParameterSource(Map.of("total", 111, "ids", List.of(1, 2))),
                new MapSqlParameterSource(Map.of("total", 222, "ids", List.of(3, 3)))});
    }

    public void wrongSetter() {
        jdbc.batchUpdate(INSERT, List.of(5, 6), 2, (statement, id) -> statement.setInt(1, id));
    }

    public void completeSetter() {
        jdbc.batchUpdate(INSERT, List.of(5, 6), 2, (statement, id) -> {
            statement.setInt(1, id);
            statement.setInt(2, 77);
        });
    }
}
