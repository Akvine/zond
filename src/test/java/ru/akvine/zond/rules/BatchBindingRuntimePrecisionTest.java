package ru.akvine.zond.rules;

import accuracy.BatchCommands;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.DaoQueryParameterMismatchRule;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class BatchBindingRuntimePrecisionTest {
    private final SingleConnectionDataSource database = new SingleConnectionDataSource("jdbc:h2:mem:", true);
    private final JdbcTemplate jdbc = new JdbcTemplate(database);
    private final BatchCommands commands = new BatchCommands(jdbc);

    @BeforeEach
    public void prepare() {
        jdbc.execute("create table receipt (id int primary key, total int not null)");
    }

    @AfterEach
    public void release() {
        database.destroy();
    }

    @Test
    public void firstRowFailsButLaterShortRowCanSilentlyReuseThePreviousParameter() {
        assertThatThrownBy(commands::missingFirstValue).isInstanceOf(DataAccessException.class);
        commands.incompleteLaterRow();
        assertThat(totals()).containsExactly(25, 25);
    }

    @Test
    public void onlyMissingNamesMatterAndNamedExpansionUsesTheFirstShape() {
        assertThatThrownBy(commands::missingNamedValue).isInstanceOf(DataAccessException.class);
        commands.completeRows();
        commands.shorterListInSecondUpdate();
        assertThat(totals()).containsExactly(111, 222, 222);
        commands.stableListWidth();
        assertThat(totals()).containsExactly(111, 111, 222);
        assertThatThrownBy(commands::longerListInSecondUpdate).isInstanceOf(DataAccessException.class);
        commands.excessNamedKeysAreAllowed();
        assertThat(jdbc.queryForObject("select total from receipt where id=4", Integer.class)).isEqualTo(42);
    }

    @Test
    public void setterWithOnlyOneOfTwoParametersFails() {
        assertThatThrownBy(commands::wrongSetter).isInstanceOf(DataAccessException.class);
        commands.completeSetter();
        assertThat(totals()).containsExactly(77, 77);
    }

    @Test
    public void analyzerIdentifiesTheSixFailingOrSilentlyIncorrectMethodsAndOnlyThose() throws IOException {
        String code = Files.readString(Path.of("src/test/java/accuracy/BatchCommands.java"));
        List<String> lines = code.lines().toList();
        List<Violation> findings = RuleTests.check(new DaoQueryParameterMismatchRule(), code);
        assertThat(findings).extracting(issue -> method(lines, issue.line())).containsExactlyInAnyOrder(
                "missingFirstValue", "incompleteLaterRow", "missingNamedValue",
                "shorterListInSecondUpdate", "longerListInSecondUpdate", "wrongSetter");
        assertThat(findings).anySatisfy(issue -> assertThat(issue.message()).contains("total"));
        assertThat(findings).anySatisfy(issue -> assertThat(issue.message()).contains("ids"));
    }

    private List<Integer> totals() {
        return jdbc.queryForList("select total from receipt order by id", Integer.class);
    }

    private String method(List<String> lines, int line) {
        for (int index = line - 1; index >= 0; index--) {
            String text = lines.get(index).trim();
            if (text.startsWith("public void ")) {
                return text.substring("public void ".length(), text.indexOf('('));
            }
        }
        throw new AssertionError("Нет метода для строки " + line);
    }
}
