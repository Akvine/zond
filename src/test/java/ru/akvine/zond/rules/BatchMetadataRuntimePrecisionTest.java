package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class BatchMetadataRuntimePrecisionTest {
    @Test
    public void firstRowProvidesDefaultTypesForFollowingRows() {
        try (SingleConnectionDataSource db = new SingleConnectionDataSource("jdbc:h2:mem:", true)) {
            MetadataProbe probe = new MetadataProbe(db);
            NamedParameterJdbcTemplate template = new NamedParameterJdbcTemplate(probe);
            String query = "select cast(:id as integer)";
            MapSqlParameterSource typed = new MapSqlParameterSource("id", new SqlParameterValue(Types.INTEGER, null));
            MapSqlParameterSource untyped = new MapSqlParameterSource("id", null);
            template.batchUpdate(query, new SqlParameterSource[] { typed, untyped });
            assertThat(probe.rows()).isEmpty();
            template.batchUpdate(query, new SqlParameterSource[] { untyped, typed });
            assertThat(probe.rows()).containsExactly(1);
            template.batchUpdate(query, new SqlParameterSource[] {
                    new MapSqlParameterSource("id", 1), untyped, untyped });
            assertThat(probe.rows()).containsExactly(1, 2, 3);
        }
    }

    @Test
    public void unknownAndOtherWithoutTypeNameUseMetadataForNull() {
        try (SingleConnectionDataSource db = new SingleConnectionDataSource("jdbc:h2:mem:", true)) {
            MetadataProbe probe = new MetadataProbe(db);
            NamedParameterJdbcTemplate template = new NamedParameterJdbcTemplate(probe);
            String query = "select cast(:id as integer)";
            MapSqlParameterSource nameOnly = new MapSqlParameterSource("id", null);
            nameOnly.registerTypeName("id", "INTEGER");
            template.batchUpdate(query, new SqlParameterSource[] {
                    nameOnly, new MapSqlParameterSource().addValue("id", null, Types.OTHER),
                    new MapSqlParameterSource().addValue("id", null, Types.OTHER, "INTEGER") });
            assertThat(probe.rows()).containsExactly(1, 2);
        }
    }

    @Test
    public void shortTypeArrayFallsBackToMetadataOnlyForUncoveredNulls() {
        try (SingleConnectionDataSource db = new SingleConnectionDataSource("jdbc:h2:mem:", true)) {
            MetadataProbe probe = new MetadataProbe(db);
            String sql = "select cast(? as integer), cast(? as integer)";
            probe.batchUpdate(sql, Collections.singletonList(new Object[] {null, 1}), new int[] {Types.INTEGER});
            assertThat(probe.rows()).isEmpty();
            probe.batchUpdate(sql, Collections.singletonList(new Object[] {1, null}), new int[] {Types.INTEGER});
            assertThat(probe.rows()).containsExactly(1);
        }
    }

    /** Перехватывает только чтение метаданных. Параметры устанавливает сам Spring на реальном JDBC statement. */
    public static final class MetadataProbe extends JdbcTemplate {
        private final SingleConnectionDataSource db;
        private final List<Integer> reads = new ArrayList<>();
        private int currentRow;

        public MetadataProbe(SingleConnectionDataSource db) {
            super(db);
            this.db = db;
        }

        public List<Integer> rows() {
            return List.copyOf(reads);
        }

        @Override
        public int[] batchUpdate(String sql, BatchPreparedStatementSetter setter) {
            try (PreparedStatement target = db.getConnection().prepareStatement(sql)) {
                PreparedStatement observed = observe(target);
                int size = setter.getBatchSize();
                for (int index = 0; index < size; index++) {
                    currentRow = index + 1;
                    setter.setValues(observed, index);
                }
                return new int[size];
            } catch (SQLException failure) {
                throw new AssertionError(failure);
            }
        }

        private PreparedStatement observe(PreparedStatement target) {
            return (PreparedStatement) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] {PreparedStatement.class}, (proxy, method, args) -> {
                        if (method.getName().equals("getParameterMetaData")) {
                            reads.add(currentRow);
                        }
                        try {
                            return method.invoke(target, args);
                        } catch (InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
        }
    }
}
