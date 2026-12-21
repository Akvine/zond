package ru.akvine.zond.rules;

import accuracy.InvoiceQueries;
import com.github.javaparser.ast.body.MethodDeclaration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.jdbc.IncorrectResultSetColumnCountException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.DaoQueryParameterMismatchRule;
import ru.akvine.zond.rules.logical.EmptyJdbcBatchRule;
import ru.akvine.zond.rules.logical.JdbcBeanPropertyMappingRule;
import ru.akvine.zond.rules.logical.JdbcColumnTypeMismatchRule;
import ru.akvine.zond.rules.logical.JdbcLossyConversionRule;
import ru.akvine.zond.rules.logical.JdbcScalarProjectionRule;
import ru.akvine.zond.rules.logical.NullableAggregateUnboxingRule;
import ru.akvine.zond.rules.logical.ResultSetColumnIndexRule;
import ru.akvine.zond.rules.logical.ResultSetColumnLabelRule;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class JdbcRuntimePrecisionTest {
    private static final String SCHEMA = "create table invoice (id integer primary key,"
            + " caption varchar(100) not null, amount decimal(20, 2) not null)";
    private static final BigDecimal AMOUNT = new BigDecimal("9007199254740993.01");

    private final SingleConnectionDataSource database = new SingleConnectionDataSource("jdbc:h2:mem:", true);
    private InvoiceQueries queries;
    private ScanContext context;

    @BeforeEach
    public void prepare() throws IOException {
        JdbcTemplate jdbc = new JdbcTemplate(database);
        jdbc.execute(SCHEMA);
        jdbc.update("insert into invoice values (?, ?, ?)", 7, "April", AMOUNT);
        queries = new InvoiceQueries(jdbc);
        String code = Files.readString(Path.of("src/test/java/accuracy/InvoiceQueries.java"));
        context = EnterpriseSamples.sample("@@src/main/java/accuracy/InvoiceQueries.java\n" + code
                + "\n@@src/main/resources/db/migration/V1__invoice.sql\n" + SCHEMA + ";");
    }

    @AfterEach
    public void close() {
        database.destroy();
    }

    @Test
    public void checksTheSameScalarAndCursorReadsThatFailAtRuntime() {
        assertThatThrownBy(queries::twoColumns).isInstanceOf(IncorrectResultSetColumnCountException.class);
        assertThat(queries.oneColumn()).isEqualTo(7);
        assertThatThrownBy(queries::wrongLabel).isInstanceOf(DataAccessException.class);
        assertThat(queries.correctLabel()).isEqualTo(7);
        assertThatThrownBy(queries::wrongIndex).isInstanceOf(DataAccessException.class);
        assertThat(queries.correctIndex()).isEqualTo(7);
        assertThatThrownBy(queries::emptyMaximum).isInstanceOf(NullPointerException.class);
        assertThat(queries.defaultMaximum()).isZero();

        verify(new JdbcScalarProjectionRule(), "twoColumns");
        verify(new ResultSetColumnLabelRule(), "wrongLabel");
        verify(new ResultSetColumnIndexRule(), "wrongIndex");
        verify(new NullableAggregateUnboxingRule(), "emptyMaximum");
    }

    @Test
    public void verifiesThatOnlyTheNonEmptyBatchChangesTheInvoice() {
        assertThat(queries.emptyMapBatch()).isEmpty();
        assertThat(queries.complete().getCaption()).isEqualTo("April");
        assertThat(queries.emptySourceBatch()).isEmpty();
        assertThat(queries.complete().getCaption()).isEqualTo("April");
        assertThat(queries.oneEmptyParameterSet()).containsExactly(1);
        assertThat(queries.complete().getCaption()).isEqualTo("May");

        assertThat(new EmptyJdbcBatchRule().check(context.sources().getFirst()))
                .extracting(this::method).containsExactly("emptyMapBatch", "emptySourceBatch");
    }

    @Test
    public void verifiesBothDirectionsOfBeanMappingAndNamedParameters() {
        assertThatThrownBy(queries::missingProperty).isInstanceOf(InvalidDataAccessApiUsageException.class);
        assertThat(queries.presentProperty()).isEqualTo(1);
        assertThatThrownBy(queries::missingMapKey).isInstanceOf(InvalidDataAccessApiUsageException.class);
        assertThat(queries.presentMapKey()).isEqualTo(1);
        assertThatThrownBy(queries::incomplete).isInstanceOf(InvalidDataAccessApiUsageException.class);
        assertThat(queries.complete().getCaption()).isEqualTo("April");

        verify(new JdbcBeanPropertyMappingRule(), "incomplete");
        List<Violation> findings = new DaoQueryParameterMismatchRule().check(context.sources().getFirst());
        assertThat(findings).extracting(this::method).containsExactlyInAnyOrder("missingProperty", "missingMapKey");
    }

    @Test
    public void distinguishesAConversionFailureFromSilentRounding() {
        assertThatThrownBy(queries::invalidType).isInstanceOf(DataAccessException.class);
        assertThat(queries.exact()).isEqualByComparingTo(AMOUNT);
        assertThat(BigDecimal.valueOf(queries.rounded())).isNotEqualByComparingTo(AMOUNT);

        verify(new JdbcColumnTypeMismatchRule(), "invalidType");
        verify(new JdbcLossyConversionRule(), "rounded");
    }

    private void verify(ContextRule rule, String expected) {
        assertThat(rule.checkContext(context)).as(rule.code()).extracting(this::method).containsExactly(expected);
    }

    private String method(Violation finding) {
        return context.sources().getFirst().nodesOf(MethodDeclaration.class).stream()
                .filter(method -> method.getRange().orElseThrow().begin.line <= finding.line()
                        && method.getRange().orElseThrow().end.line >= finding.line())
                .map(MethodDeclaration::getNameAsString)
                .findFirst().orElseThrow();
    }
}
