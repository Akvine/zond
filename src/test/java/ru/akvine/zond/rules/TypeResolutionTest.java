package ru.akvine.zond.rules;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.IgnoredResultRule;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loggers;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.MethodReceivers;
import ru.akvine.zond.rules.support.Repositories;
import ru.akvine.zond.rules.support.Types;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Разрешение типов на файлах, загруженных так же, как при настоящем сканировании: с решателем типов
 */
class TypeResolutionTest {
    private static final String PACKAGE = "demo";

    @TempDir
    Path dir;

    @Test
    public void resolvesTypesDeclaredInOtherFiles() throws IOException {
        List<SourceFile> sources = load(Map.of(
                "Account", """
                        package demo;

                        import java.math.BigDecimal;
                        import java.util.List;

                        public class Account {
                            public double rate;

                            public BigDecimal balance() { return BigDecimal.ZERO; }
                            public List<String> owners() { return List.of(); }
                            public byte[] raw() { return new byte[0]; }
                        }
                        """,
                "Sample", """
                        package demo;

                        class Sample {
                            void run(Account account) {
                                use(account.balance());
                                use(account.owners().get(0));
                                use(account.raw());
                                use(account.rate);
                                var copy = account;
                                use(copy.balance().negate());
                                use(account.missing());
                            }
                        }
                        """));

        assertThat(typeOfArgument(sources, "account.balance()")).contains("BigDecimal");
        assertThat(typeOfArgument(sources, "account.owners().get(0)")).contains("String");
        assertThat(typeOfArgument(sources, "account.raw()")).contains("byte[]");
        assertThat(typeOfArgument(sources, "account.rate")).contains("double");
        assertThat(typeOfArgument(sources, "copy.balance().negate()")).contains("BigDecimal");
        // Метода нет - тип неизвестен, но сканирование не падает
        assertThat(typeOfArgument(sources, "account.missing()")).isEmpty();
    }

    @Test
    public void classNameIsNotValue() throws IOException {
        List<SourceFile> sources = load(Map.of("Sample", """
                package demo;

                class Sample {
                    String run(int number) {
                        return String.valueOf(number);
                    }
                }
                """));

        MethodCallExpr call = call(sources, "String.valueOf(number)");

        assertThat(LocalTypes.typeOf(call.getScope().orElseThrow())).isEmpty();
        assertThat(LocalTypes.typeOf(call)).contains("String");
    }

    @Test
    public void takesTypeOfLombokGetterFromField() throws IOException {
        List<SourceFile> sources = load(Map.of(
                "User", """
                        package demo;

                        @Data
                        public class User {
                            private String name;
                            private boolean active;
                        }
                        """,
                "Plain", """
                        package demo;

                        public class Plain {
                            private String name;
                        }
                        """,
                "Sample", """
                        package demo;

                        class Sample {
                            void run(User user, Plain plain) {
                                use(user.getName());
                                use(user.isActive());
                                use(plain.getName());
                            }
                        }
                        """));

        assertThat(typeOfArgument(sources, "user.getName()")).contains("String");
        assertThat(typeOfArgument(sources, "user.isActive()")).contains("boolean");
        // Геттера нет ни в коде, ни от Lombok
        assertThat(typeOfArgument(sources, "plain.getName()")).isEmpty();
    }

    @Test
    public void resolvesLibraryTypesOnlyWithClasspath() throws IOException, URISyntaxException {
        Map<String, String> files = Map.of("Sample", """
                package demo;

                import org.assertj.core.api.SoftAssertions;

                class Sample {
                    void run(SoftAssertions softly) {
                        use(softly.errorsCollected());
                    }
                }
                """);
        Path library = Path.of(SoftAssertions.class.getProtectionDomain().getCodeSource().getLocation().toURI());

        assertThat(typeOfArgument(load(files), "softly.errorsCollected()")).isEmpty();
        assertThat(typeOfArgument(load(files, List.of(library)), "softly.errorsCollected()")).contains("List");
    }

    @Test
    public void knowsRepositoryByTypeNotByName() throws IOException {
        List<SourceFile> sources = load(Map.of(
                "Users", """
                        package demo;

                        public interface Users extends JpaRepository<User, Long> {
                        }
                        """,
                "Storage", """
                        package demo;

                        @Repository
                        public class Storage {
                            public void store(String value) {}
                        }
                        """,
                "Sample", """
                        package demo;

                        class Sample {
                            private Users users;
                            private Storage storage;
                            private String userDao;
                            private Unknown orderRepository;

                            void run() {
                                users.findAll();
                                storage.store("x");
                                userDao.length();
                                orderRepository.findAll();
                            }
                        }
                        """));

        // Предок JpaRepository в библиотеке, которой нет, - он известен только по имени из extends
        assertThat(Repositories.isRepositoryCall(call(sources, "users.findAll()"))).isTrue();
        assertThat(Repositories.isRepositoryCall(call(sources, "storage.store(\"x\")"))).isTrue();
        // Имя похоже на репозиторий, но это строка
        assertThat(Repositories.isRepositoryCall(call(sources, "userDao.length()"))).isFalse();
        // Тип неизвестен - остается проверка по имени
        assertThat(Repositories.isRepositoryCall(call(sources, "orderRepository.findAll()"))).isTrue();
    }

    @Test
    public void ownTypeNamedRepositoryWithoutStorageIsNotDatabase() throws IOException {
        List<SourceFile> sources = load(Map.of(
                "Repository", """
                        package demo;

                        public interface Repository extends LifecycleComponent {
                            RepositoryMetadata getMetadata();
                            static void assertSnapshotMetaThread() {}
                        }
                        """,
                "ProjectRepo", """
                        package demo;

                        public record ProjectRepo(String projectId, String name) {}
                        """,
                "UserRepository", """
                        package demo;

                        public interface UserRepository {
                            Optional<User> findById(Long id);
                        }
                        """,
                "Sample", """
                        package demo;

                        class Sample {
                            private Repository repository;
                            private ProjectRepo projectRepo;
                            private UserRepository userRepository;

                            void run() {
                                repository.getMetadata();
                                Repository.assertSnapshotMetaThread();
                                projectRepo.name();
                                userRepository.findById(1L);
                            }
                        }
                        """));

        // Репозиторий снапшотов Elasticsearch и record - свои типы, никак не связанные с хранилищем;
        // статический метод вызывается у типа, а не у бина
        assertThat(Repositories.isRepositoryCall(call(sources, "repository.getMetadata()"))).isFalse();
        assertThat(Repositories.isRepositoryCall(call(sources, "Repository.assertSnapshotMetaThread()"))).isFalse();
        assertThat(Repositories.isRepositoryCall(call(sources, "projectRepo.name()"))).isFalse();
        // Порт гексагональной архитектуры узнаем по методу запроса
        assertThat(Repositories.isRepositoryCall(call(sources, "userRepository.findById(1L)"))).isTrue();
    }

    @Test
    public void storageIsKnownByImplementation() throws IOException {
        List<SourceFile> sources = load(Map.of(
                "AdministrationDAO", """
                        package demo;

                        public interface AdministrationDAO {
                            String getGlobalProperty(String name);
                        }
                        """,
                "RuleRepository", """
                        package demo;

                        public interface RuleRepository {
                            Rule byName(String name);
                        }
                        """,
                "HibernateRuleRepository", """
                        package demo;

                        import org.hibernate.SessionFactory;

                        class HibernateRuleRepository implements RuleRepository {
                            private SessionFactory sessionFactory;
                            public Rule byName(String name) { return null; }
                        }
                        """,
                "OrderRepository", """
                        package demo;

                        public interface OrderRepository {
                            Order byNumber(String number);
                        }
                        """,
                "OrderRepositoryAdapter", """
                        package demo;

                        class OrderRepositoryAdapter implements OrderRepository {
                            private OrderJpaRepository jpa;
                            public Order byNumber(String number) { return jpa.byNumber(number); }
                        }
                        """,
                "IWorkflowRepository", """
                        package demo;

                        public interface IWorkflowRepository {
                            Workflow get(Long id);
                        }
                        """,
                "WorkflowRepository", """
                        package demo;

                        class WorkflowRepository implements IWorkflowRepository {
                            private final Map<Long, Workflow> workflows = new ConcurrentHashMap<>();
                            public Workflow get(Long id) { return workflows.get(id); }
                        }
                        """,
                "Sample", """
                        package demo;

                        class Sample {
                            private AdministrationDAO dao;
                            private RuleRepository ruleRepository;
                            private OrderRepository orderRepository;
                            private IWorkflowRepository workflowRepository;

                            void run() {
                                dao.getGlobalProperty("locale");
                                ruleRepository.byName("x");
                                orderRepository.byNumber("1");
                                workflowRepository.get(1L);
                            }
                        }
                        """));

        // DAO - всегда хранилище; интерфейс без признаков базы, реализация которого работает с Hibernate или
        // отдает вызовы репозиторию Spring Data, - тоже. Кеш в памяти - нет
        assertThat(Repositories.isRepositoryCall(call(sources, "dao.getGlobalProperty(\"locale\")"))).isTrue();
        assertThat(Repositories.isRepositoryCall(call(sources, "ruleRepository.byName(\"x\")"))).isTrue();
        assertThat(Repositories.isRepositoryCall(call(sources, "orderRepository.byNumber(\"1\")"))).isTrue();
        assertThat(Repositories.isRepositoryCall(call(sources, "workflowRepository.get(1L)"))).isFalse();
    }

    @Test
    public void knowsLoggerByType() throws IOException {
        List<SourceFile> sources = load(Map.of("Sample", """
                package demo;

                import java.util.logging.Logger;

                class Sample {
                    private final Logger audit = Logger.getLogger("audit");
                    private final StringBuilder log = new StringBuilder();

                    void run() {
                        audit.info("done");
                        log.append("done");
                        log.info("done");
                        logger.info("done");
                    }
                }
                """));

        assertThat(Loggers.isLogCall(call(sources, "audit.info(\"done\")"))).isTrue();
        assertThat(Loggers.isLogCall(call(sources, "log.info(\"done\")"))).isFalse();
        assertThat(Loggers.isLogCall(call(sources, "logger.info(\"done\")"))).isTrue();
    }

    @Test
    public void ownClassIsNotLibraryClassWithSameName() throws IOException {
        List<SourceFile> sources = load(Map.of(
                "Files", """
                        package demo;

                        public class Files {
                            public static String readString(String name) { return name; }
                        }
                        """,
                "Sample", """
                        package demo;

                        class Sample {
                            void run() throws Exception {
                                Files.readString("a.txt");
                                java.nio.file.Files.readString(java.nio.file.Path.of("a.txt"));
                            }
                        }
                        """));

        assertThat(MethodCalls.isCallOn(call(sources, "Files.readString(\"a.txt\")"), "Files", "readString"))
                .isFalse();
        assertThat(MethodCalls.isCallOn(
                call(sources, "java.nio.file.Files.readString(java.nio.file.Path.of(\"a.txt\"))"),
                "Files", "readString")).isTrue();
    }

    @Test
    public void rulesSeeTypesFromOtherFiles() throws IOException {
        List<SourceFile> sources = load(Map.of(
                "Holder", """
                        package demo;

                        public class Holder {
                            public String name() { return "x"; }
                            public StringBuilder builder() { return new StringBuilder(); }
                        }
                        """,
                "Sample", """
                        package demo;

                        class Sample {
                            void run(Holder holder) {
                                holder.name().trim();
                                holder.builder().reverse();
                            }
                        }
                        """));
        IgnoredResultRule rule = new IgnoredResultRule();

        List<Integer> lines = sources.stream()
                .flatMap(source -> rule.check(source).stream())
                .map(Violation::line)
                .toList();

        assertThat(lines).containsExactly(5);
    }

    @Test
    public void solverReusesLoadedTrees() throws IOException {
        List<SourceFile> sources = load(Map.of(
                "Storage", """
                        package demo;

                        public class Storage {
                            public void store(String value) {}
                        }
                        """,
                "Sample", """
                        package demo;

                        class Sample {
                            void run(Storage storage) {
                                storage.store("x");
                                "x".trim();
                                storage.missing();
                            }
                        }
                        """));
        CompilationUnit storage = sources.stream()
                .filter(source -> source.path().getFileName().toString().equals("Storage.java"))
                .map(SourceFile::unit)
                .findFirst()
                .orElseThrow();
        MethodCallExpr projectCall = call(sources, "storage.store(\"x\")");

        // Файл, который уже загружен, решатель второй раз не разбирает: объявление - узел того же дерева
        assertThat(Types.declaration(projectCall))
                .hasValueSatisfying(method -> assertThat(method.findCompilationUnit()).containsSame(storage));
        assertThat(Types.isLibraryCall(projectCall)).isFalse();
        assertThat(Types.isLibraryCall(call(sources, "\"x\".trim()"))).isTrue();
        // Неразрешенный вызов не считается ни своим, ни библиотечным - и при повторном вопросе тоже
        MethodCallExpr missing = call(sources, "storage.missing()");
        assertThat(Types.declaration(missing)).isEmpty();
        assertThat(Types.isLibraryCall(missing)).isFalse();
        assertThat(Types.isLibraryCall(missing)).isFalse();
    }

    private List<SourceFile> load(Map<String, String> files) throws IOException {
        return load(files, List.of());
    }

    /**
     * @param files имя класса -> исходный код; файлы кладутся в каталог пакета demo
     */
    private List<SourceFile> load(Map<String, String> files, List<Path> classpath) throws IOException {
        Path packageDirectory = Files.createDirectories(dir.resolve(PACKAGE));
        for (Map.Entry<String, String> file : files.entrySet()) {
            Files.writeString(packageDirectory.resolve(file.getKey() + ".java"), file.getValue());
        }
        return new FileSystemSourceLoader().load(dir, path -> true, classpath).sources();
    }

    private MethodCallExpr call(List<SourceFile> sources, String text) {
        return sources.stream()
                .flatMap(source -> source.unit().findAll(MethodCallExpr.class).stream())
                .filter(call -> call.toString().equals(text))
                .findFirst()
                .orElseThrow(() -> new AssertionError("В коде нет вызова " + text));
    }

    // Тип выражения, переданного в use(...)
    private Optional<String> typeOfArgument(List<SourceFile> sources, String text) {
        Expression argument = sources.stream()
                .flatMap(source -> source.unit().findAll(MethodCallExpr.class).stream())
                .filter(call -> call.getNameAsString().equals("use") && call.getArgument(0).toString().equals(text))
                .map(call -> call.getArgument(0))
                .findFirst()
                .orElseThrow(() -> new AssertionError("В коде нет use(" + text + ")"));
        return LocalTypes.typeOf(argument);
    }

    @Test
    public void onlyGeneratedMethodsBypassTheSourceLookup() throws IOException {
        List<SourceFile> sources = load(Map.of("Sample", """
                package demo;
                @Data @Accessors(chain = true)
                class Model {
                    public String name;
                    public boolean enabled;
                }
                class Sample {
                    public Model field;
                    public void check(Model input) {
                        use(input.getName());
                        use(input.isEnabled());
                        use(new Model().getName());
                        use(input.setName("a"));
                        use(this.field.getName());
                        use(input.getClass());
                        use(input.setName("a", "b"));
                        use(input.getMissing());
                    }
                }
                """));

        for (String text : List.of("input.getName()", "input.isEnabled()", "new Model().getName()",
                "input.setName(\"a\")", "this.field.getName()")) {
            MethodCallExpr site = call(sources, text);
            assertThat(MethodReceivers.generatedAccessor(site)).as(text).isTrue();
            assertThat(Types.declaration(site)).as(text).isEmpty();
            assertThat(Types.resolve(site)).as(text).isPresent();
        }
        assertThat(typeOfArgument(sources, "input.setName(\"a\")")).contains("Model");
        assertThat(typeOfArgument(sources, "this.field.getName()")).contains("String");
        assertThat(typeOfArgument(sources, "input.isEnabled()")).contains("boolean");
        for (String text : List.of("input.getClass()", "input.setName(\"a\", \"b\")", "input.getMissing()")) {
            assertThat(MethodReceivers.generatedAccessor(call(sources, text))).as(text).isFalse();
        }
    }

    @Test
    public void handwrittenInheritedAndAnonymousImplementationsKeepTheirOwnReturnType() throws IOException {
        List<SourceFile> sources = load(Map.of("Sample", """
                package demo;
                @Data class Custom {
                    public String key;
                    public Integer getKey() { return 1; }
                    public Integer setKey(String s) { return s.length(); }
                }
                class Parent {
                    public Long getKey() { return 1L; }
                }
                @Data class Inherited extends Parent { public String key; }
                interface Key {
                    public default Long getKey() { return 2L; }
                }
                @Data class Implemented implements Key { public String key; }
                @Data class Named { public String key; }
                class Sample {
                    public void check(Custom direct, Inherited inherited, Implemented implemented) {
                        use(direct.getKey());
                        use(direct.setKey("p"));
                        use(inherited.getKey());
                        use(implemented.getKey());
                        use(new Named() { public Integer getKey() { return 3; } }.getKey());
                    }
                }
                """));

        for (String text : List.of("direct.getKey()", "direct.setKey(\"p\")",
                "inherited.getKey()", "implemented.getKey()")) {
            MethodCallExpr site = call(sources, text);
            assertThat(MethodReceivers.generatedAccessor(site)).as(text).isFalse();
            assertThat(Types.declaration(site)).as(text).isPresent();
            assertThat(typeOfArgument(sources, text)).as(text).contains(text.startsWith("direct") ? "Integer" : "Long");
        }
        MethodCallExpr anonymous = sources.stream().flatMap(source -> source.nodesOf(MethodCallExpr.class).stream())
                .filter(site -> site.getScope().filter(Expression::isObjectCreationExpr).isPresent())
                .findFirst().orElseThrow();
        assertThat(MethodReceivers.generatedAccessor(anonymous)).isFalse();
    }
}
