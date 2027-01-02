package ru.akvine.zond.models;

import java.nio.file.Path;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Пути тестового кода и тестовой обвязки: src/test, ci/tests, e2e, integrationTest. Настройки, образы и
 * docker-compose из таких каталогов в рабочую среду не попадают: пароли в них - учебные, образы - для стенда
 */
public final class TestPaths {
    private static final Set<String> TEST_DIRECTORIES = Set.of(
            "test", "tests", "javatests", "integrationTest", "integration-test", "integration-tests", "testFixtures");
    private static final Set<String> CODE_ROOTS = Set.of("java", "kotlin", "scala", "groovy");

    // CI и каталоги окружений важны для настроек. Файл конвейера и пакет с именем it можно проверять как обычно.
    private static final Set<String> TEST_ENVIRONMENTS = Set.of("it", "e2e", ".github", ".gitlab", ".circleci");

    // Наборы исходников Gradle рядом с src/test: src/internalClusterTest, src/javaRestTest, src/heapPressureTest
    private static final Pattern TEST_SOURCE_SET = Pattern.compile("[a-z][A-Za-z0-9]*(Test|Tests|TestFixtures)");
    private static final String SOURCE_DIRECTORY = "src";
    // Примеры и демо: activiti-examples, examples, samples, demo
    private static final Pattern SAMPLE_DIRECTORY =
            Pattern.compile("(?i)(.*[-_])?(examples?|samples?|demos?)([-_].*)?");

    private TestPaths() {
    }

    public static boolean isTest(Path path) {
        return matches(path, 0, true);
    }

    /** Родительские каталоги выбранного проекта не определяют, относится ли его файл к тестам. */
    public static boolean isTestSource(Path root, Path file) {
        Path absoluteRoot = root.toAbsolutePath().normalize();
        Path absoluteFile = file.toAbsolutePath().normalize();
        if (!absoluteFile.startsWith(absoluteRoot)) {
            return matches(file, 0, false);
        }
        return matches(absoluteFile, absoluteRoot.getNameCount(), false);
    }

    private static boolean matches(Path path, int start, boolean includeEnvironments) {
        String previous = "";
        String parent = "";
        int position = 0;
        for (Path part : path) {
            String name = part.toString();
            // Внутри src/main/java компоненты пути уже задают пакет, например org.framework.test.
            // Распознаём корень и при сканировании непосредственно из каталога исходников.
            if (SOURCE_DIRECTORY.equals(parent) && "main".equals(previous) && CODE_ROOTS.contains(name)) {
                return false;
            }
            if (position >= start && (TEST_DIRECTORIES.contains(name) || isTestSourceSet(previous, name)
                    || includeEnvironments && TEST_ENVIRONMENTS.contains(name))) {
                return true;
            }
            parent = previous;
            previous = name;
            position++;
        }
        return false;
    }

    /**
     * @return true для кода примеров и демо: examples/ForwardingService.java, activiti-examples/...
     */
    public static boolean isSample(Path path) {
        for (Path part : path) {
            if (SAMPLE_DIRECTORY.matcher(part.toString()).matches()) {
                return true;
            }
        }
        return false;
    }

    /**
     * @return true для набора исходников с тестами: src/integTest, src/yamlRestTest. Сам src/main и каталоги
     * с таким именем глубже (пакет com.shop.loadTest) не подходят
     */
    public static boolean isTestSourceSet(String parent, String name) {
        return SOURCE_DIRECTORY.equals(parent) && TEST_SOURCE_SET.matcher(name).matches();
    }
}
