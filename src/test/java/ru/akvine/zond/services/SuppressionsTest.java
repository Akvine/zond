package ru.akvine.zond.services;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.Violation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class SuppressionsTest {
    @Test
    public void namedSuppressionKeepsOtherRulesVisible(@TempDir Path root) throws IOException {
        Path file = root.resolve("Sample.java");
        Files.writeString(file, """
                // zond:ignore-file TransactionOnPrivateMethodRule
                class Sample {
                    // zond:ignore CheckMagicNumberRule
                    int retries = 42;
                    int delay = 300;
                }
                """);
        Suppressions filter = new Suppressions();
        assertThat(filter.isSuppressed(issue(file, 5, "jr:1", "TransactionOnPrivateMethodRule"))).isTrue();
        assertThat(filter.isSuppressed(issue(file, 4, "jr:40", "MagicNumberRule"))).isTrue();
        assertThat(filter.isSuppressed(issue(file, 5, "jr:40", "MagicNumberRule"))).isFalse();
        assertThat(filter.isSuppressed(issue(file, 4, "jr:112", "LongMethodRule"))).isFalse();
    }

    public Violation issue(Path file, int line, String code, String name) {
        return new Violation(ErrorLevel.MAJOR, ErrorType.LOGICAL, code, name, file, line, "message");
    }
}
