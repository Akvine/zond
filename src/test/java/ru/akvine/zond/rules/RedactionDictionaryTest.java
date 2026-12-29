package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.rules.support.privacy.PrivateDataIndex;
import ru.akvine.zond.rules.support.privacy.PrivateText;
import ru.akvine.zond.rules.support.privacy.RedactionDictionary;
import ru.akvine.zond.rules.support.privacy.ReportValues;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

public class RedactionDictionaryTest {
    @TempDir
    public Path folder;

    @Test
    public void protectsCopiesFromExtraResourcesEvenWhenALaterRuleOmitsTheLabel() throws IOException {
        List<TextFile> files = new ArrayList<>();
        files.add(new TextFile(folder.resolve("seed.sql"), List.of(
                "INSERT INTO users (username,password) VALUES ('A','fixtureZ1!sql');"), TextFileType.SQL));
        additional(files, "local.env", "DB_PASSWORD=fixtureZ1!env");
        additional(files, "request.http", "Authorization: Bearer testSentinel917Zd");
        additional(files, "clients.csv", "name,secret\nName,fixtureZ1!csv");
        additional(files, "access.json", "{\"apiKey\":\"fixtureZ1!json\"}");
        additional(files, "app.yaml", "service:\n  secret: ${ENV:fixtureZ1!yml}");
        additional(files, "wiki.md", "# example\npassword=fixtureZ1!md");
        ScanContext context = new ScanContext(folder, List.of(), List.of(), files);
        PrivateDataIndex.of(context.forModule(List.of(), List.of(), files));
        ReportValues values = new ReportValues(context);
        for (String extension : List.of("sql", "env", "csv", "json", "yml", "md")) {
            assertThat(values.mask("Повторяется 'fixtureZ1!" + extension + "' в строке 10"))
                    .as(extension).isEqualTo("Повторяется '[скрыто]' в строке 10");
        }
        assertThat(values.mask("Копия testSentinel917Zd")).isEqualTo("Копия [скрыто]");
        assertThat(values.mask("Повторяется 'fixtureZ1!control'")).contains("fixtureZ1!control");
        ScanContext independent = new ScanContext(folder, List.of(), List.of(), List.of());
        assertThat(new ReportValues(independent).mask("Копия fixtureZ1!env")).contains("fixtureZ1!env");
    }

    public void additional(List<TextFile> files, String name, String content) throws IOException {
        Path path = Files.writeString(folder.resolve(name), content);
        files.add(new TextFile(path, List.of(), TextFileType.SENSITIVE_RESOURCE));
    }

    @Test
    public void rejectsHashCollisionsAndCoversOverlappingValues() {
        RedactionDictionary dictionary = new RedactionDictionary();
        dictionary.remember("unitAa");
        assertThat("unitAa".hashCode()).isEqualTo("unitBB".hashCode());
        assertThat(dictionary.mask("unitBB, unitAa")).isEqualTo("unitBB, " + PrivateText.MASK);
        dictionary.remember("unitAaExtra");
        dictionary.remember("ExtraValue");
        assertThat(dictionary.mask("<unitAaExtraValue>")).isEqualTo("<[скрыто]>");
        dictionary.remember("708");
        assertThat(dictionary.mask("Числа '708', 17089")).isEqualTo("Числа '[скрыто]', 17089");
    }

    @Test
    public void manyEqualPrefixesAndConcurrentModulesDoNotAffectTheResult() {
        RedactionDictionary dictionary = new RedactionDictionary();
        IntStream.range(0, 10_000).parallel().forEach(i -> dictionary.remember("fixture-prefix-" + i + "!"));
        String text = "fixture-prefix-300! fixture-prefix-9999! fixture-prefix-42! fixture-prefix-11111!";
        assertThat(dictionary.mask(text)).isEqualTo("[скрыто] [скрыто] [скрыто] fixture-prefix-11111!");
    }

    @Test
    public void limitsApplyToDistinctValuesAndFailClosed() {
        RedactionDictionary dictionary = new RedactionDictionary();
        String value = "fixture-prefix-" + "x".repeat(4_000);
        for (int i = 0; i < 600; i++) {
            dictionary.remember(value);
        }
        assertThat(dictionary.mask("Обычная строка")).isEqualTo("Обычная строка");
        for (int i = 0; i < 600; i++) {
            dictionary.remember(value + i);
        }
        assertThat(dictionary.mask("Частичные данные fixture-prefix-")).doesNotContain("fixture-prefix-");
    }
}
