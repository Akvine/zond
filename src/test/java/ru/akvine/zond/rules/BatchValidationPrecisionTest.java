package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import accuracy.BatchUpload;
import accuracy.BatchUpload.Reading;
import accuracy.BatchUpload.Upload;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.exceptions.UnhandledNumberFormatRule;

public class BatchValidationPrecisionTest {
    private final UnhandledNumberFormatRule rule = new UnhandledNumberFormatRule();

    @Test
    public void verifiesTheEntireChainAgainstTheExecutedImport() throws IOException {
        BatchUpload api = new BatchUpload();
        Reading valid = new Reading("2.5", "1");
        assertThat(api.submit(new Upload(List.of(valid)))).isTrue();
        assertThat(api.submit(new Upload(List.of(valid, new Reading("bad", "1"))))).isFalse();
        assertThatThrownBy(() -> api.submit(new Upload(List.of(valid, new Reading("2", "bad")))))
                .isInstanceOf(NumberFormatException.class);
        assertThat(RuleTests.lines(rule, read())).containsExactly(72);
    }

    @Test
    public void requiresARejectionForEveryInvalidRowBeforeStorage() throws IOException {
        String source = read();
        for (String variant : List.of(
                source.replace("fields.put(\"mass\", \"invalid\");", "log(failure);"),
                source.replace("if (fields.isEmpty())", "fields.clear(); if (fields.isEmpty())"),
                source.replace("if (fields.isEmpty())", "if (enabled() || fields.isEmpty())"),
                source.replace("return new RowError(fields);", "return null;"),
                source.replace("errors.add(issue);", "if (enabled()) { errors.add(issue); }"),
                source.replace("issue != null", "issue == null"),
                source.replace("row instanceof Reading", "row instanceof Reading && enabled()"),
                source.replace("RowError issue =", "if (skip(row)) { return; } RowError issue ="),
                source.replace("return errors;", "errors.clear(); return errors;"),
                source.replace("return errors;", "return new ArrayList<>();"),
                source.replace("!problems.isEmpty()", "problems.isEmpty()"),
                source.replace("if (!problems", "problems.clear(); if (!problems"),
                source.replace("return false;", "log(problems);"),
                source.replace("store(upload);", "store(another);"),
                source.replace("store(upload);", "submitWithoutChecking(upload); store(upload);"),
                source.replace("store(upload);", "if (enabled()) { store(upload); }").replace(
                        "List<RowError> problems", "if (skip(upload)) { store(upload); return true; } List<RowError> problems"))) {
            assertThat(RuleTests.lines(rule, variant)).as(variant).containsExactly(71, 72);
        }
    }

    @Test
    public void doesNotTrustUnknownOrModifiedRows() throws IOException {
        String source = read();
        for (String variant : List.of(
                source.replace("store(upload);", "upload.getRows().add(new Reading(\"x\", \"1\")); store(upload);"),
                source.replace("rows.forEach(item", "change(rows); rows.forEach(item"),
                source.replace("Double.parseDouble(reading", "change(reading); Double.parseDouble(reading"),
                source.replace("Double.parseDouble(reading", "reading.setMass(\"bad\"); Double.parseDouble(reading"),
                source.replace("return errors;", "reorderAndAppend(upload.getRows()); return errors;"),
                source.replace("Double.parseDouble(input", "Float.parseFloat(input"),
                source.replace("input.getMass()", "input.getQuantity()"),
                source.replace("Reading reading = (Reading) item", "Other reading = (Other) item"),
                source.replace("private final String mass;", "private final String mass; public String getMass() { return next(); }"),
                source.replace("private final List<?> rows;", "private final List<?> rows; public List<?> getRows() { return next(); }"))) {
            assertThat(RuleTests.lines(rule, variant)).as(variant).containsExactly(71, 72);
        }
    }

    private String read() throws IOException {
        return Files.readString(Path.of("src/test/java/accuracy/BatchUpload.java"));
    }
}
