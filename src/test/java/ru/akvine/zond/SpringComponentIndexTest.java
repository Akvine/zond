package ru.akvine.zond;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import ru.akvine.zond.indexer.SpringComponentIndex;
import ru.akvine.zond.rules.Rule;
import ru.akvine.zond.rules.TestRuleCatalog;
import ru.akvine.zond.services.Scanner;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class SpringComponentIndexTest {
    @Component
    @Profile("only-at-runtime")
    public static class Обработчик {
    }

    @Test
    public void indexCoversRuleCatalogAndComposedAnnotationsWithoutEvaluatingProfiles(@TempDir Path directory)
            throws ReflectiveOperationException, IOException {
        Path output = directory.resolve("META-INF/spring.components");
        SpringComponentIndex.write(output, ZondApplication.class.getPackageName());
        Properties components = new Properties();
        try (InputStream input = Files.newInputStream(output)) {
            components.load(input);
        }
        List<String> rules = TestRuleCatalog.load().stream().map(Rule::getClass).map(Class::getName).toList();
        assertThat(components.stringPropertyNames()).containsAll(rules)
                .contains(Scanner.class.getName(), ZondApplication.class.getName(), Обработчик.class.getName())
                .doesNotContain(SpringComponentIndex.class.getName(), SpringComponentIndexTest.class.getName());
        assertThat(components.values()).containsOnly(Component.class.getName());
        assertThat(Files.readAllLines(output)).isSorted().doesNotHaveDuplicates();
    }

    @Test
    public void anEmptyIndexMustNotSilentlyDisableComponentDiscovery(@TempDir Path directory) {
        Path output = directory.resolve("spring.components");
        assertThatThrownBy(() -> SpringComponentIndex.write(output, "example.without.components"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(output).doesNotExist();
    }
}
