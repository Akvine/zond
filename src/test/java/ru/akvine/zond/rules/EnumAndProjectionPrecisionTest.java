package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.PossibleNullDereferenceRule;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class EnumAndProjectionPrecisionTest {
    @Test
    public void onlyEqualityWithActualEnumEntriesProvesPresence() {
        String source = """
                enum Mode {
                    BEFORE, AFTER;
                    public static Mode optional;
                }
                class Usage {
                    public void known(@Nullable Mode value) {
                        if (value == Mode.BEFORE || Mode.AFTER == value) { value.name(); }
                    }
                    public void different(@Nullable Mode value) {
                        if (Mode.BEFORE != value) { value.name(); }
                    }
                    public void ordinary(@Nullable Mode value) {
                        if (value == Mode.optional) { value.name(); }
                    }
                    public void mixed(@Nullable Mode value, boolean flag) {
                        if (value == Mode.AFTER || flag) { value.name(); }
                    }
                    public void updated(@Nullable Mode value, @Nullable Mode other) {
                        if (value == Mode.AFTER) {
                            value = other;
                            value.name();
                        }
                    }
                    public void earlyReturn(@Nullable Mode value) {
                        if (value != Mode.AFTER) { return; }
                        value.name();
                    }
                }
                """;
        assertThat(new PossibleNullDereferenceRule().checkProject(RuleTests.project(Map.of("Usage.java", source))))
                .extracting(Violation::line).containsExactly(10, 13, 16, 21);
    }

    @Test
    public void clockDoesNotTurnAnEmptyResultIntoANullCell() throws SQLException {
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:clock_cases");
                Statement statement = connection.createStatement()) {
            statement.execute("create table ticks (expiry timestamp)");
            try (ResultSet empty = statement.executeQuery("select current_timestamp from ticks")) {
                assertThat(empty.next()).isFalse();
            }
            statement.execute("insert into ticks values (null)");
            try (ResultSet values = statement.executeQuery("select current_timestamp, expiry from ticks")) {
                assertThat(values.next()).isTrue();
                assertThat(values.getTimestamp(1)).isNotNull();
                assertThat(values.getTimestamp(2)).isNull();
            }
        }
    }
}
