package ru.akvine.zond.services;

import com.github.javaparser.ast.body.MethodDeclaration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.FileKind;
import ru.akvine.zond.loaders.FileSystemConfigLoader;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.loaders.FileSystemTextFileLoader;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.ScanResult;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.printers.FilePrinter;
import ru.akvine.zond.printers.ReportFormatter;
import ru.akvine.zond.rules.Rule;
import ru.akvine.zond.rules.codesmell.FieldInjectionRule;
import ru.akvine.zond.rules.codesmell.UnusedClassRule;
import ru.akvine.zond.rules.logical.AutowiredOnStaticFieldRule;
import ru.akvine.zond.rules.logical.CircularDependencyRule;
import ru.akvine.zond.rules.logical.DdlAutoRule;
import ru.akvine.zond.rules.logical.SqlDestructiveStatementRule;
import ru.akvine.zond.rules.logical.TransactionOnPrivateMethodRule;
import ru.akvine.zond.rules.logical.TransactionalSelfInvocationRule;
import ru.akvine.zond.rules.logical.UnstableDependencyVersionRule;
import ru.akvine.zond.rules.security.SecretInConfigRule;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ScannerTest {
    // Правила, которые печатают один и тот же файл из разных потоков
    private static final int PRINTING_RULES = 8;
    private static final int PRINTS_PER_RULE = 200;
    private static final int PRINTING_ATTEMPTS = 5;
    private static final int FIRST_PRINTING_CODE = 9000;

    private final Scanner scanner = new Scanner(
            new FileSystemSourceLoader(),
            new FileSystemConfigLoader(),
            new FileSystemTextFileLoader(),
            List.of(new TransactionOnPrivateMethodRule()),
            (number, total, rule) -> {},
                RuleSettings.empty());

    @Test
    public void reportsProgressForEachRuleInCodeOrder(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("Sample.java"), "class Sample {}");
        List<String> progress = new ArrayList<>();
        Scanner ordered = new Scanner(
                new FileSystemSourceLoader(),
                new FileSystemConfigLoader(),
                new FileSystemTextFileLoader(),
                List.of(
                        new AutowiredOnStaticFieldRule(),
                        new TransactionalSelfInvocationRule(),
                        new TransactionOnPrivateMethodRule()),
                (number, total, rule) -> progress.add(number + " / " + total + " " + rule.code()),
                RuleSettings.empty());

        ordered.scan(dir);

        assertThat(progress).containsExactly("1 / 3 jr:1", "2 / 3 jr:2", "3 / 3 jr:4");
    }

    @Test
    public void scansDirectoryAndWritesReport(@TempDir Path dir) throws IOException {
        Path sources = Files.createDirectories(dir.resolve("src/nested"));
        Files.writeString(sources.resolve("Bad.java"), """
                class Bad {
                    @Transactional
                    private void save() {}
                }
                """);
        Files.writeString(sources.resolve("Good.java"), """
                class Good {
                    @Transactional
                    public void save() {}
                }
                """);
        Files.writeString(sources.resolve("Broken.java"), "class Broken {");
        Files.writeString(sources.resolve("notes.txt"), "@Transactional private void x() {}");

        ScanResult result = scanner.scan(dir.resolve("src"));

        assertThat(result.filesCount()).isEqualTo(2);
        assertThat(result.rulesCount()).isEqualTo(1);
        assertThat(result.violations()).hasSize(1);
        assertThat(result.violations().get(0).file().getFileName()).hasToString("Bad.java");
        assertThat(result.violations().get(0).line()).isEqualTo(2);
        assertThat(result.failedFiles()).extracting(path -> path.getFileName().toString())
                .containsExactly("Broken.java");

        Path report = dir.resolve("out/report.txt");
        new FilePrinter(new ReportFormatter(), report).print(result);

        assertThat(Files.readString(report))
                .contains("Найдено проблем: 1")
                .contains("[jr:1]")
                .contains("Bad.java:2")
                .contains("Broken.java");
    }

    @Test
    public void findingsSurviveDeadCodeCheckWhenNothingIsUnused(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("Application.java"), """
                @SpringBootApplication
                class Application {
                    private final OrderService orders;
                    public static void main(String[] args) {
                        SpringApplication.run(Application.class, args);
                    }
                }
                """);
        Files.writeString(dir.resolve("OrderService.java"), """
                @Service
                class OrderService {
                    @Transactional
                    private void save() {}
                }
                """);
        // jr:206 включено, а неиспользуемых классов в проекте нет: находки остальных правил остаются на месте
        Scanner withDeadCodeCheck = new Scanner(
                new FileSystemSourceLoader(),
                new FileSystemConfigLoader(),
                new FileSystemTextFileLoader(),
                List.of(new TransactionOnPrivateMethodRule(), new UnusedClassRule()),
                (number, total, rule) -> {},
                RuleSettings.empty());

        ScanResult result = withDeadCodeCheck.scan(dir);

        assertThat(result.violations()).extracting(Violation::ruleCode).containsExactly("jr:1");
    }

    @Test
    public void softenedFindingKeepsItsLevel(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("AssetService.java"),
                "@Service class AssetService { @Autowired private ProfileService profiles; }");
        Files.writeString(dir.resolve("ProfileService.java"),
                "@Service class ProfileService { @Autowired private AssetService assets; }");
        Files.writeString(dir.resolve("application.yml"), "spring.main.allow-circular-references: true\n");
        // jr:147 - CRITICAL, но цикл при разрешенных циклических ссылках правило понижает до MINOR
        List<Rule> rules = List.of(new CircularDependencyRule());
        Scanner defaults = new Scanner(new FileSystemSourceLoader(), new FileSystemConfigLoader(),
                new FileSystemTextFileLoader(), rules, (number, total, rule) -> {}, RuleSettings.empty());

        assertThat(defaults.scan(dir).violations()).extracting(Violation::errorLevel).containsExactly(ErrorLevel.MINOR);
        // Отсев по уровню смотрит на саму находку, а не только на уровень правила
        assertThat(defaults.scan(dir, ScanOptions.parse("", "MAJOR")).violations()).isEmpty();

        // Уровень из настроек заменяет уровень всех находок правила
        Scanner configured = new Scanner(new FileSystemSourceLoader(), new FileSystemConfigLoader(),
                new FileSystemTextFileLoader(), rules, (number, total, rule) -> {},
                RuleSettings.of(Map.of("jr-147.level", "MAJOR")));
        assertThat(configured.scan(dir).violations()).extracting(Violation::errorLevel).containsExactly(ErrorLevel.MAJOR);
    }

    @Test
    public void skipsRulesDisabledByOptions(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("Sample.java"), """
                @Service
                class Sample {
                    @Autowired
                    private Repository repository;

                    @Transactional
                    private void save() {}
                }
                """);
        // jr:1 - CRITICAL, jr:6 - MINOR
        Scanner twoRules = new Scanner(
                new FileSystemSourceLoader(),
                new FileSystemConfigLoader(),
                new FileSystemTextFileLoader(),
                List.of(new TransactionOnPrivateMethodRule(), new FieldInjectionRule()),
                (number, total, rule) -> {},
                RuleSettings.empty());

        assertThat(twoRules.scan(dir).violations()).extracting(violation -> violation.ruleCode())
                .containsExactly("jr:6", "jr:1");

        ScanResult byCode = twoRules.scan(dir, ScanOptions.parse("jr:1", ""));
        assertThat(byCode.violations()).extracting(violation -> violation.ruleCode()).containsExactly("jr:6");
        assertThat(byCode.rulesCount()).isEqualTo(1);
        assertThat(byCode.disabledRulesCount()).isEqualTo(1);

        ScanResult byName = twoRules.scan(dir, ScanOptions.parse("FieldInjectionRule", ""));
        assertThat(byName.violations()).extracting(violation -> violation.ruleCode()).containsExactly("jr:1");

        ScanResult byLevel = twoRules.scan(dir, ScanOptions.parse("", "MAJOR"));
        assertThat(byLevel.violations()).extracting(violation -> violation.ruleCode()).containsExactly("jr:1");
        assertThat(byLevel.disabledRulesCount()).isEqualTo(1);
    }

    @Test
    public void hidesViolationsSuppressedByComments(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("Bad.java"), """
                class Bad {
                    @Transactional
                    private void first() {}
                    // zond:ignore jr:1 - знаем, исправим позже
                    @Transactional
                    private void second() {}
                    @Transactional // zond:ignore
                    private void third() {}
                    // zond:ignore jr:999
                    @Transactional
                    private void fourth() {}
                }
                """);
        Files.writeString(dir.resolve("FileLevel.java"), """
                // zond:ignore-file TransactionOnPrivateMethodRule
                class FileLevel {
                    @Transactional
                    private void save() {}
                }
                """);
        // Слово внутри строкового литерала подавлением не считается
        Files.writeString(dir.resolve("Literal.java"), """
                class Literal {
                    @Transactional private void save() { String text = "zond:ignore"; }
                }
                """);

        ScanResult result = scanner.scan(dir);

        assertThat(result.violations())
                .extracting(violation -> violation.file().getFileName() + ":" + violation.line())
                .containsExactly("Bad.java:2", "Bad.java:10", "Literal.java:2");
        assertThat(result.suppressedCount()).isEqualTo(3);
        assertThat(new ReportFormatter().format(result))
                .contains("Найдено проблем: 3 (скрыто комментариями zond:ignore: 3)");
    }

    @Test
    public void findingsInBuildOutputAreNotReported(@TempDir Path dir) throws IOException {
        String code = """
                class Sample {
                    @Transactional
                    private void save() {}
                }
                """;
        // Копия исходника от форматтера, сгенерированный код и пакет, который просто называется build
        for (String path : List.of("src/main/java/Main.java", "build/spotless/src/main/java/Main.java",
                "target/generated-sources/Generated.java", "src/main/java/com/shop/build/Builder.java")) {
            Path file = dir.resolve(path);
            Files.createDirectories(file.getParent());
            Files.writeString(file, code);
        }

        ScanResult result = scanner.scan(dir);

        assertThat(result.filesCount()).isEqualTo(4);
        assertThat(result.violations())
                .extracting(violation -> violation.file().getFileName().toString())
                .containsExactlyInAnyOrder("Main.java", "Builder.java");
    }

    @Test
    public void formatterCopyDoesNotHideNullableReturnOrProduceSelfDuplication(@TempDir Path dir) throws IOException {
        Scanner scanner = new Scanner(new FileSystemSourceLoader(), new FileSystemConfigLoader(),
                new FileSystemTextFileLoader(), List.of(
                        new ru.akvine.zond.rules.codesmell.DuplicateCodeRule(),
                        new ru.akvine.zond.rules.logical.PossibleNullDereferenceRule()),
                (number, total, rule) -> {}, RuleSettings.empty());
        Path src = Files.createDirectories(dir.resolve("mod/src/main/java/sample"));
        Path copy = Files.createDirectories(dir.resolve("mod/build/spotless-clean/spotlessJava/src/main/java/sample"));
        Files.writeString(src.resolve("Client.java"), """
                package sample;
                class Client {
                    int use(Store store, boolean found) { return store.lookup(found).length(); }
                }
                """);
        String store = """
                package sample;
                class Store {
                    String lookup(boolean found) {
                        if (!found) {
                            return null;
                        }
                        StringBuilder text = new StringBuilder();
                        text.append("a");
                        text.append("b");
                        text.append("c");
                        text.append("d");
                        text.append("e");
                        return text.toString();
                    }
                }
                """;
        Files.writeString(src.resolve("Store.java"), store);
        Files.writeString(copy.resolve("Store.java"), store.replace("return null;", "return null; // formatted"));
        for (int pass = 0; pass < 2; pass++) {
            ScanResult result = scanner.scan(dir);
            assertThat(result.filesCount()).isEqualTo(3);
            assertThat(result.violations()).extracting(v -> v.ruleCode() + " " + v.file().getFileName() + ":" + v.line())
                    .containsExactly("jr:324 Client.java:3");
        }
    }

    @Test
    public void findingsInVendoredCodeAreNotReported(@TempDir Path dir) throws IOException {
        String code = """
                class Sample {
                    @Transactional
                    private void save() {}
                }
                """;
        // Чужая библиотека в third_party и vendor, а рядом пакет проекта, который просто называется vendor
        for (String path : List.of("src/main/java/Main.java", "third_party/java/proguard/src/proguard/Value.java",
                "vendor/lib/Lib.java", "src/main/java/com/shop/vendor/Vendor.java")) {
            Path file = dir.resolve(path);
            Files.createDirectories(file.getParent());
            Files.writeString(file, code);
        }

        ScanResult result = scanner.scan(dir);

        assertThat(result.filesCount()).isEqualTo(4);
        assertThat(result.violations())
                .extracting(violation -> violation.file().getFileName().toString())
                .containsExactlyInAnyOrder("Main.java", "Vendor.java");
    }

    @Test
    public void serviceDirectoriesAreNotScanned(@TempDir Path dir) throws IOException {
        String code = """
                class Sample {
                    @Transactional
                    private void save() {}
                }
                """;
        // Копия проекта в git worktree и обертка Maven - не код проекта
        for (String path : List.of("src/main/java/Main.java",
                ".claude/worktrees/feature/src/main/java/Main.java", ".mvn/wrapper/MavenWrapperDownloader.java")) {
            Path file = dir.resolve(path);
            Files.createDirectories(file.getParent());
            Files.writeString(file, code);
        }

        ScanResult result = scanner.scan(dir);

        assertThat(result.filesCount()).isEqualTo(1);
        assertThat(result.violations()).hasSize(1);
    }

    @Test
    public void javatestsAndIntegrationTestsAreTests(@TempDir Path dir) throws IOException {
        String code = """
                class Sample {
                    @Transactional
                    private void save() {}
                }
                """;
        // Bazel и Google кладут тесты в javatests, Gradle - в integrationTest и другие наборы вида
        // src/internalClusterTest; пакет it и пакет loadTest внутри src/main - обычный код
        for (String path : List.of("src/main/java/Main.java", "src/javatests/com/google/MainTest.java",
                "src/integrationTest/java/MainIT.java", "src/main/java/com/company/it/Helpdesk.java",
                "server/src/internalClusterTest/java/ClusterIT.java", "src/heapPressureTest/java/PressureIT.java",
                "src/main/java/com/company/loadTest/Generator.java")) {
            Path file = dir.resolve(path);
            Files.createDirectories(file.getParent());
            Files.writeString(file, code);
        }

        ScanResult result = scanner.scan(dir);

        assertThat(result.violations())
                .extracting(violation -> violation.file().getFileName().toString())
                .containsExactlyInAnyOrder("Main.java", "Helpdesk.java", "Generator.java");
    }

    @Test
    public void findingsInGeneratedCodeAreNotReported(@TempDir Path dir) throws IOException {
        String body = """
                class Sample {
                    @Transactional
                    private void save() {}
                }
                """;
        Path sources = Files.createDirectories(dir.resolve("src/main/java"));
        Files.writeString(sources.resolve("Plain.java"), body);
        Files.writeString(sources.resolve("MapPutCodec.java"), """
                /*
                 * This file is auto-generated by the Hazelcast Client Protocol Code Generator.
                 * To change this file, edit the templates or the protocol definitions and regenerate it.
                 */
                """ + body);
        Files.writeString(sources.resolve("Annotated.java"), "@Generated(\"protoc\")\n" + body);
        Files.writeString(sources.resolve("Mentioned.java"), body.replace("private void save() {}",
                "private void save() {\n        // ids are generated by the database\n    }"));

        ScanResult result = scanner.scan(dir);

        // Шапка с "auto-generated" и @Generated на классе - код генератора; комментарий в методе - нет
        assertThat(result.violations())
                .extracting(violation -> violation.file().getFileName().toString())
                .containsExactlyInAnyOrder("Plain.java", "Mentioned.java");
    }

    @Test
    public void skipsTestDirectoriesWhenAsked(@TempDir Path dir) throws IOException {
        String code = """
                class Sample {
                    @Transactional
                    private void save() {}
                }
                """;
        Path main = Files.createDirectories(dir.resolve("src/main/java"));
        Path test = Files.createDirectories(dir.resolve("src/test/java/nested"));
        Files.writeString(main.resolve("Main.java"), code);
        Files.writeString(test.resolve("MainTest.java"), code);
        Files.writeString(dir.resolve("src/test/application.properties"), "spring.jpa.hibernate.ddl-auto=validate\n");
        ScanOptions skipTests = ScanOptions.defaults().withSkipTests(true);

        // По умолчанию тесты читаются, но правило о коде приложения к ним не применяется
        ScanResult testRulesOnly = scanner.scan(dir);
        assertThat(testRulesOnly.filesCount()).isEqualTo(3);
        assertThat(testRulesOnly.violations())
                .extracting(violation -> violation.file().getFileName().toString())
                .containsExactly("Main.java");

        ScanResult everything = scanner.scan(dir, ScanOptions.defaults().withTestRulesOnly(false));
        assertThat(everything.filesCount()).isEqualTo(3);
        assertThat(everything.violations()).hasSize(2);
        assertThat(everything.testsSkipped()).isFalse();

        ScanResult withoutTests = scanner.scan(dir, skipTests);
        assertThat(withoutTests.filesCount()).isEqualTo(1);
        assertThat(withoutTests.violations())
                .extracting(violation -> violation.file().getFileName().toString())
                .containsExactly("Main.java");
        assertThat(new ReportFormatter().format(withoutTests)).contains("Файлов проверено: 1 (каталоги test пропущены)");

        // Если сканировать попросили сам каталог test, он проверяется
        assertThat(scanner.scan(dir.resolve("src/test"), skipTests).violations()).hasSize(1);
    }

    @Test
    public void suppressesViolationsInConfigFiles(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("application.properties"), """
                spring.jpa.hibernate.ddl-auto=update
                # zond:ignore jr:204
                spring.datasource.password=s3cret
                app.api.token=abcdef
                """);
        Scanner configRules = new Scanner(
                new FileSystemSourceLoader(),
                new FileSystemConfigLoader(),
                new FileSystemTextFileLoader(),
                List.of(new DdlAutoRule(), new SecretInConfigRule()),
                (number, total, rule) -> {},
                RuleSettings.empty());

        ScanResult result = configRules.scan(dir);

        assertThat(result.violations()).extracting(violation -> violation.ruleCode() + ":" + violation.line())
                .containsExactly("jr:200:1", "jr:204:4");
        assertThat(result.suppressedCount()).isEqualTo(1);
    }

    @Test
    public void scansSqlAndBuildFilesAndSuppressesTheirViolations(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("V1__init.sql"), """
                drop table first_table;
                -- zond:ignore jr:290 - таблица пуста
                drop table second_table;
                """);
        Files.writeString(dir.resolve("pom.xml"), """
                <project>
                  <dependencies>
                    <dependency>
                      <groupId>com.example</groupId>
                      <artifactId>core</artifactId>
                      <version>1.0-SNAPSHOT</version>
                    </dependency>
                    <!-- zond:ignore -->
                    <dependency>
                      <groupId>com.example</groupId>
                      <artifactId>api</artifactId>
                      <version>1.0-SNAPSHOT</version>
                    </dependency>
                  </dependencies>
                </project>
                """);
        // Каталог сборки не просматривается
        Path target = Files.createDirectories(dir.resolve("target/classes"));
        Files.writeString(target.resolve("V2__copy.sql"), "drop table third_table;\n");
        Scanner textRules = new Scanner(
                new FileSystemSourceLoader(),
                new FileSystemConfigLoader(),
                new FileSystemTextFileLoader(),
                List.of(new SqlDestructiveStatementRule(), new UnstableDependencyVersionRule()),
                (number, total, rule) -> {},
                RuleSettings.empty());

        ScanResult result = textRules.scan(dir);

        assertThat(result.filesCount()).isEqualTo(2);
        assertThat(result.violations())
                .extracting(violation -> violation.file().getFileName() + ":" + violation.line())
                .containsExactlyInAnyOrder("V1__init.sql:1", "pom.xml:3");
        assertThat(result.suppressedCount()).isEqualTo(2);
    }

    @Test
    public void skipsFileKindsSwitchedOffByOptions(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("V1__init.sql"), "drop table old_table;\n");
        Files.writeString(dir.resolve("application.properties"), "spring.jpa.hibernate.ddl-auto=update\n");
        Scanner twoKinds = new Scanner(
                new FileSystemSourceLoader(),
                new FileSystemConfigLoader(),
                new FileSystemTextFileLoader(),
                List.of(new DdlAutoRule(), new SqlDestructiveStatementRule()),
                (number, total, rule) -> {},
                RuleSettings.empty());

        assertThat(twoKinds.scan(dir).violations()).extracting(violation -> violation.ruleCode())
                .containsExactly("jr:290", "jr:200");

        ScanResult withoutSql = twoKinds.scan(dir, ScanOptions.defaults().withSkippedKinds(Set.of(FileKind.SQL)));
        assertThat(withoutSql.violations()).extracting(violation -> violation.ruleCode()).containsExactly("jr:200");
        assertThat(withoutSql.filesCount()).isEqualTo(1);

        ScanResult withoutConfig = twoKinds.scan(dir, ScanOptions.defaults().withSkippedKinds(Set.of(FileKind.CONFIG)));
        assertThat(withoutConfig.violations()).extracting(violation -> violation.ruleCode()).containsExactly("jr:290");

        ScanResult nothing = twoKinds.scan(dir, ScanOptions.defaults().withSkippedKinds(Set.of(FileKind.values())));
        assertThat(nothing.violations()).isEmpty();
        assertThat(nothing.filesCount()).isZero();
    }

    @Test
    public void parallelScanGivesSameResultAsSequential(@TempDir Path dir) throws IOException {
        for (int number = 0; number < 40; number++) {
            Files.writeString(dir.resolve("Sample" + number + ".java"), """
                    @Service
                    class Sample%d {
                        @Autowired
                        private Repository repository;
                        @Autowired
                        private static Clock clock;

                        @Transactional
                        private void save() {}

                        public void run() { save(); }
                    }
                    """.formatted(number));
        }
        Files.writeString(dir.resolve("application.properties"), "spring.jpa.hibernate.ddl-auto=update\n");
        Files.writeString(dir.resolve("V1__init.sql"), "drop table old_table;\n");
        Scanner manyRules = new Scanner(
                new FileSystemSourceLoader(),
                new FileSystemConfigLoader(),
                new FileSystemTextFileLoader(),
                List.of(
                        new AutowiredOnStaticFieldRule(),
                        new TransactionalSelfInvocationRule(),
                        new TransactionOnPrivateMethodRule(),
                        new FieldInjectionRule(),
                        new DdlAutoRule(),
                        new SqlDestructiveStatementRule()),
                (number, total, rule) -> {},
                RuleSettings.empty());

        ScanResult sequential = manyRules.scan(dir, ScanOptions.defaults().withThreads(1));
        ScanResult parallel = manyRules.scan(dir, ScanOptions.defaults().withThreads(4));
        ScanResult allCores = manyRules.scan(dir, ScanOptions.defaults().withThreads(0));

        assertThat(sequential.violations()).isNotEmpty();
        assertThat(parallel.violations()).isEqualTo(sequential.violations());
        assertThat(allCores.violations()).isEqualTo(sequential.violations());
        assertThat(parallel.filesCount()).isEqualTo(sequential.filesCount());
    }

    // Правила в разных потоках печатают один и тот же файл - целиком и по частям. Раньше такая проверка
    // время от времени обрывалась ConcurrentModificationException: в консоли это была «Ошибка: null»
    @Test
    public void rulesPrintTheSameFileFromSeveralThreads(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("Sample.java"), """
                class Sample {
                    void first() {
                        int a = 1;
                    }

                    void second() {
                        if (true) {
                            first();
                        }
                    }
                }
                """);
        Set<String> printed = ConcurrentHashMap.newKeySet();
        List<Rule> printing = new ArrayList<>();
        for (int number = 0; number < PRINTING_RULES; number++) {
            printing.add(new PrintingRule(number, printed));
        }
        Scanner parallel = new Scanner(
                new FileSystemSourceLoader(),
                new FileSystemConfigLoader(),
                new FileSystemTextFileLoader(),
                printing,
                (number, total, rule) -> {},
                RuleSettings.empty());

        for (int attempt = 0; attempt < PRINTING_ATTEMPTS; attempt++) {
            parallel.scan(dir, ScanOptions.defaults().withThreads(PRINTING_RULES));
        }

        // Файл целиком и два его метода: текст один и тот же, какой бы поток и когда его ни печатал
        assertThat(printed).hasSize(3);
        // Конец строки в напечатанном тот же, что в файле, в какой бы системе ни шла проверка
        assertThat(printed).noneMatch(text -> text.contains("\r"));
    }

    @Test
    public void failedRuleIsNamedInTheError(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("Sample.java"), "class Sample {}");
        Scanner failing = new Scanner(
                new FileSystemSourceLoader(),
                new FileSystemConfigLoader(),
                new FileSystemTextFileLoader(),
                List.of(new FailingRule()),
                (number, total, rule) -> {},
                RuleSettings.empty());

        // У ConcurrentModificationException нет текста: без правила и вида ошибки в консоли было бы «Ошибка: null»
        assertThatThrownBy(() -> failing.scan(dir))
                .isInstanceOf(RuleFailedException.class)
                .hasMessageContaining("FailingRule (jr:1)")
                .hasMessageContaining("java.util.ConcurrentModificationException")
                .hasMessageContaining("FailingRule.check");
    }

    @Test
    public void failureWithoutTextIsDescribedByKindAndPlace() {
        String described = Failures.describe(new ConcurrentModificationException());

        assertThat(described)
                .startsWith("java.util.ConcurrentModificationException (")
                .contains("ScannerTest.failureWithoutTextIsDescribedByKindAndPlace")
                .doesNotContain("null");
        assertThat(Failures.describe(new IllegalStateException("нет файла")))
                .startsWith("java.lang.IllegalStateException: нет файла (");
    }

    // Правило, которое падает ошибкой без текста
    private static class FailingRule extends TransactionOnPrivateMethodRule {
        @Override
        public List<Violation> check(SourceFile sourceFile) {
            throw new ConcurrentModificationException();
        }
    }

    // Правило, которое только печатает код, как это делают настоящие правила: нечетные - файл целиком,
    // четные - его методы
    private static class PrintingRule extends TransactionOnPrivateMethodRule {
        private final int number;
        private final Set<String> printed;

        public PrintingRule(int number, Set<String> printed) {
            this.number = number;
            this.printed = printed;
        }

        @Override
        public String code() {
            return "jr:" + (FIRST_PRINTING_CODE + number);
        }

        @Override
        public String name() {
            return "PrintingRule" + number;
        }

        @Override
        public List<Violation> check(SourceFile sourceFile) {
            for (int time = 0; time < PRINTS_PER_RULE; time++) {
                if (number % 2 == 1) {
                    printed.add(sourceFile.unit().toString());
                } else {
                    sourceFile.unit().findAll(MethodDeclaration.class).forEach(method -> printed.add(method.toString()));
                }
            }
            return List.of();
        }
    }
}
