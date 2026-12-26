package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.rules.performance.UntypedBatchParametersRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class BatchParameterTypesPrecisionTest {
    @TempDir
    private Path root;

    @Test
    public void registrationsBelongToAnIndividualSourceAndKeyBeforeTheCall() {
        assertThat(lines("""
                MapSqlParameterSource first = new MapSqlParameterSource("id", input);
                first.registerSqlType("id", Types.INTEGER);
                named.batchUpdate(sql, new SqlParameterSource[] { first });
                MapSqlParameterSource other = new MapSqlParameterSource().addValue("id", input);
                other.registerSqlType("ignored", Types.INTEGER);
                named.batchUpdate(sql, new SqlParameterSource[] { other });
                other.registerSqlType("id", Types.INTEGER);
                named.batchUpdate(sql, new SqlParameterSource[] { other });
                MapSqlParameterSource last = new MapSqlParameterSource();
                last.addValue("id", input);
                last.registerTypeName("id", "INTEGER");
                named.batchUpdate(sql, new SqlParameterSource[] { last });
                if (flag) { last.registerSqlType("id", Types.INTEGER); }
                named.batchUpdate(sql, new SqlParameterSource[] { last });
                """)).containsExactly(6, 12, 14);
    }

    @Test
    public void mixedParametersAreCheckedByKeyOnEveryRow() {
        assertThat(lines("""
                named.batchUpdate("insert into t values (:id)", new MapSqlParameterSource[] {
                    new MapSqlParameterSource().addValue("id", input, Types.INTEGER).addValue("memo", input) });
                named.batchUpdate("insert into t values (:id, :memo)", new SqlParameterSource[] {
                    new MapSqlParameterSource().addValue("id", input, Types.INTEGER).addValue("memo", input) });
                named.batchUpdate(sql, new SqlParameterSource[] {
                    new MapSqlParameterSource("id", 1),
                    new MapSqlParameterSource("id", input) });
                named.batchUpdate(sql, new SqlParameterSource[] {
                    new MapSqlParameterSource("id", new SqlParameterValue(Types.INTEGER, input)) });
                named.batchUpdate(sql, new SqlParameterSource[] {
                    new MapSqlParameterSource().addValue("id", input, SqlTypeValue.TYPE_UNKNOWN) });
                named.batchUpdate("DELETE FROM t where id=:{id}", new Map[] { Collections.singletonMap("id", input) });
                """)).containsExactly(3, 5, 10, 12);
    }

    @Test
    public void defaultTypesComeFromTheFirstSourceAndCanBeOverridden() {
        assertThat(lines("""
                named.batchUpdate(sql, new SqlParameterSource[] {
                    new MapSqlParameterSource("id", new SqlParameterValue(Types.INTEGER, input)),
                    new MapSqlParameterSource("id", input) });
                named.batchUpdate(sql, new SqlParameterSource[] {
                    new MapSqlParameterSource("id", input),
                    new MapSqlParameterSource().addValue("id", input, Types.INTEGER) });
                named.batchUpdate(sql, new SqlParameterSource[] {
                    new MapSqlParameterSource().addValue("id", input, Types.OTHER) });
                named.batchUpdate(sql, new SqlParameterSource[] {
                    new MapSqlParameterSource().addValue("id", input, Types.OTHER, "UUID") });
                """)).containsExactly(4, 7);
    }

    @Test
    public void noMetadataReadForProvenNonNullScalarValuesOrSqlWithoutBinds() {
        assertThat(lines("""
                named.batchUpdate(sql, new Map[] { Map.of("id", 1), Map.of("id", 2) });
                named.batchUpdate(sql, SqlParameterSourceUtils.createBatch(Map.of("id", "v")));
                named.batchUpdate(sql, new Map[] { Collections.singletonMap("id", 1L) });
                jdbc.batchUpdate(sql, List.<Object[]>of(new Object[] {1, "x"}));
                jdbc.batchUpdate(sql, Collections.singletonList(new Object[] {null}));
                named.batchUpdate("update t set k=':v' /* :v */", maps);
                named.batchUpdate("update t set k=1::int -- :v", maps);
                named.batchUpdate("update t set k=:v", maps);
                jdbc.batchUpdate("update t set k='?' -- ?", values);
                jdbc.batchUpdate("update t set k=?", values);
                """)).containsExactly(5, 8, 10);
    }

    @Test
    public void aMarkerInAnyOtherStatementIsIrrelevant() {
        assertThat(lines("""
                String marker = "registerSqlType";
                Object other = new SqlParameterValue(Types.INTEGER, input);
                named.batchUpdate(sql, maps);
                jdbc.batchUpdate(sql, values);
                named.batchUpdate(sql, sources);
                new MapSqlParameterSource("unused", input);
                """)).containsExactly(3, 4);
    }

    @Test
    public void positionalTypesApplyByColumnAndSqlParameterValueHasPrecedence() {
        assertThat(lines("""
                jdbc.batchUpdate(sql, Collections.singletonList(new Object[] {1, input}), new int[] {Types.INTEGER});
                jdbc.batchUpdate(sql, Collections.singletonList(new Object[] {input, 2}), new int[] {Types.INTEGER});
                jdbc.batchUpdate(sql, Collections.singletonList(new Object[] {new SqlParameterValue(Types.INTEGER, input)}));
                jdbc.batchUpdate(sql, Collections.singletonList(new Object[] {new SqlParameterValue(Types.INTEGER, input), input}));
                jdbc.batchUpdate("insert into t values (?,?)", values, new int[] {Types.INTEGER});
                jdbc.batchUpdate("insert into t values (?)", values, new int[0]);
                jdbc.batchUpdate("insert into t values (?)", values, new int[] {SqlTypeValue.TYPE_UNKNOWN});
                jdbc.batchUpdate("insert into t values (?)", values, new int[] {Types.INTEGER});
                jdbc.batchUpdate(sql, values, sqlTypes);
                """)).containsExactly(1, 4, 5, 6, 7);
    }

    @Test
    public void unknownOrModifiedContentDoesNotInheritAnInitializerProof() {
        assertThat(lines("""
                Map[] rows = { Map.of("id", 1) };
                rows[0] = valuesByKey();
                named.batchUpdate(sql, rows);
                Object[] row = new Object[] {1};
                populate(row);
                jdbc.batchUpdate(sql, Collections.singletonList(row));
                List<Object[]> data = Arrays.asList(new Object[] {1}, new Object[] {2});
                data.set(0, new Object[] {input});
                jdbc.batchUpdate(sql, data);
                """)).containsExactly(3, 6, 9);
    }

    @Test
    public void mapFactoriesRejectNullBeforeConvertingAStreamOfRowsToParameterSources() {
        assertThat(lines("""
                Map<String, Object>[] batchValues = cards.stream()
                    .map(card -> Map.<String, Object>of("name", card.getName(), "price", card.getPrice()))
                    .toArray(Map[]::new);
                named.batchUpdate("insert into t values (:name, :price)", SqlParameterSourceUtils.createBatch(batchValues));
                Map[] nullable = cards.stream().map(card -> Collections.singletonMap("name", card.getName()))
                    .toArray(Map[]::new);
                named.batchUpdate("insert into t values (:name)", SqlParameterSourceUtils.createBatch(nullable));
                named.batchUpdate("delete from t where id in (:ids)", new Map[] { Map.of("ids", Arrays.asList(1, null)) });
                named.batchUpdate(sql, new Map[] { Map.of("id", new SqlParameterValue(SqlTypeValue.TYPE_UNKNOWN, null)) });
                named.batchUpdate(sql, new Map[] { Map.of("id", input) });
                """)).containsExactly(7, 8, 9);
    }

    private List<Integer> lines(String body) {
        String source = """
                class Warehouse {
                    public void ship(NamedParameterJdbcTemplate named, JdbcTemplate jdbc, String sql, Object input,
                                     boolean flag, Map[] maps, List<Object[]> values, SqlParameterSource[] sources, int[] sqlTypes) {
                """ + body + "    }\n}\n";
        return new ProjectFixture(root).source("Warehouse.java", source)
                .check(new UntypedBatchParametersRule()).stream()
                .map(violation -> violation.line() - 3)
                .sorted().toList();
    }
}
