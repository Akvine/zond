package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.exceptions.UnhandledNumberFormatRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class NumericValidationPrecisionTest {
    private final UnhandledNumberFormatRule rule = new UnhandledNumberFormatRule();

    @Test
    public void matchSameValidatedFieldThroughHelperAndActualArgument() {
        String code = """
                class Api {
                    private Check check;
                    private Mapper mapper;
                    public void update(Form form, Form other) {
                        check.validate(form);
                        mapper.map(form);
                    }
                }
                class Check {
                    public void validate(Form value) { verify(value.getPercent()); }
                    private void verify(String input) {
                        try { Integer.parseInt(input); }
                        catch (NumberFormatException exception) { throw new BadRequest(); }
                    }
                }
                class Mapper {
                    public void map(Form dto) {
                        Integer.parseInt(dto.getPercent());
                        Integer.parseInt(dto.getAmount());
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(rule, code);
        assertThat(findings).hasSize(2);
        assertThat(findings.getFirst().confidence()).isEqualTo(Confidence.SUSPICION);
        assertThat(findings.getFirst().message()).contains("того же значения");
        assertThat(findings.getLast().message()).contains("NumberFormatException");
        assertThat(RuleTests.check(rule, code.replace("validate(form)", "validate(other)")))
                .extracting(Violation::message).allMatch(message -> message.contains("NumberFormatException"));
        assertThat(RuleTests.check(rule, code.replace("check.validate(form);", "")
                .replace("mapper.map(form);", "mapper.map(form); check.validate(form);")))
                .extracting(Violation::message).allMatch(message -> message.contains("NumberFormatException"));
    }

    @Test
    public void matchListElementTypeAndPropertyAcrossTwoConsumers() {
        String source = """
                class Importer {
                    private Validation validation;
                    private Writer writer;
                    public void load(Upload upload) {
                        validation.validate(upload);
                        writer.store(upload);
                    }
                }
                class Validation {
                    public void validate(Upload upload) {
                        List<?> rows = upload.getRows();
                        rows.forEach(row -> check((CsvRow) row));
                    }
                    private void check(CsvRow value) {
                        try { Double.parseDouble(value.getMass()); }
                        catch (Exception ex) { errors.add(ex); }
                    }
                }
                class Writer {
                    public void store(Upload upload) {
                        List<?> rows = upload.getRows();
                        rows.forEach(item -> {
                            CsvRow row = (CsvRow) item;
                            Double.parseDouble(row.getMass());
                        });
                    }
                }
                """;
        assertThat(RuleTests.check(rule, source)).extracting(Violation::message)
                .singleElement().asString().contains("того же значения");
        assertThat(RuleTests.check(rule, source.replace("(CsvRow) item", "(OtherRow) item")))
                .extracting(Violation::message).singleElement().asString().contains("NumberFormatException");
        assertThat(RuleTests.check(rule, source.replace("check((CsvRow) row)", "count(row)")))
                .extracting(Violation::message).singleElement().asString().contains("NumberFormatException");
    }

    @Test
    public void guardNeedsTheSameTextTransformationAndIndex() {
        String code = """
                class Input {
                    public void read(Form form) {
                        check(form);
                        store(form);
                    }
                    private void check(Form dto) {
                        String[] parts = dto.getText().trim().split(",");
                        try { Double.parseDouble(parts[1]); }
                        catch (NumberFormatException exception) { throw new BadRequest(); }
                    }
                    private void store(Form dto) {
                        String[] fields = dto.getText().trim().split(",");
                        Double.parseDouble(fields[1]);
                        Double.parseDouble(fields[0]);
                        Double.parseDouble(dto.getText().trim().split(";")[1]);
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(rule, code);
        assertThat(findings).hasSize(3);
        assertThat(findings.getFirst().message()).contains("того же значения");
        assertThat(findings.subList(1, 3)).extracting(Violation::message)
                .allMatch(message -> message.contains("NumberFormatException"));
    }

    @Test
    public void allKnownGeneratorLengthsMustFitTheTarget() {
        String code = """
                import org.apache.commons.lang3.RandomStringUtils;
                class Width { public static final int LENGTH = 8; }
                class Generator {
                    public int make(int length) {
                        return Integer.parseInt(RandomStringUtils.randomNumeric(length));
                    }
                    public void generate() { make(Width.LENGTH); make(4); }
                }
                """;
        assertThat(RuleTests.lines(rule, code)).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("make(4)", "make(10)"))).containsExactly(5);
        assertThat(RuleTests.lines(rule, code.replace("make(4)", "make(other())"))).containsExactly(5);
        assertThat(RuleTests.lines(rule, code.replace("org.apache.commons.lang3", "com.other"))).containsExactly(5);
    }

    @Test
    public void sameExceptionExplicitlyRaisedByFiniteNumberParser() {
        String code = """
                class Reader {
                    public double parseDouble(String number) {
                        double value = Double.parseDouble(number);
                        if (Double.isFinite(value)) { return value; }
                        else { throw new NumberFormatException("not finite"); }
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, code)).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("NumberFormatException", "OtherFailure"))).containsExactly(3);
    }

    @Test
    public void distinguishNumericCounterFromArbitraryPropertyAndMutation() {
        String source = """
                import org.springframework.amqp.rabbit.core.RabbitAdmin;
                class Reader {
                    private RabbitAdmin admin;
                    public long count() {
                        Properties props = admin.getQueueProperties(queue);
                        return Long.parseLong(props.get("QUEUE_MESSAGE_COUNT").toString());
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("QUEUE_MESSAGE_COUNT", "UNKNOWN"))).containsExactly(6);
        assertThat(RuleTests.lines(rule, source.replace("return Long", "change(props); return Long"))).containsExactly(6);
    }
}
