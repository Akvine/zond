package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.UnusedClassRule;
import ru.akvine.zond.rules.codesmell.UnusedMethodRule;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class UnusedDeclarationRulesTest {
    private static final Pattern QUOTED_NAME = Pattern.compile("'([^']+)'");

    private static final String MAIN = """
            class Main {
                public static void main(String[] args) {
                    Report report = new Report();
                    report.print();
                    Shape shape = new Circle();
                    shape.area();
                    List.of(report).forEach(Report::archive);
                    new Jobs();
                    new Task().run();
                    String reflective = "calledByName";
                }
            }
            """;

    private static final Map<String, String> PROJECT = Map.of(
            "Main.java", MAIN,
            "Report.java", """
                    class Report {
                        void print() {}
                        void archive() {}
                        void unusedHelper() {}
                        void calledByName() {}
                        void recursive() { recursive(); }
                        String getTitle() { return ""; }
                        public String toString() { return ""; }
                        private void hidden() {}
                    }
                    """,
            "Orphan.java", """
                    class Orphan {
                        void run() {}

                        static class Inner {
                        }
                    }
                    """,
            "Jobs.java", """
                    @Component
                    class Jobs {
                        @Scheduled(fixedDelay = 1000)
                        void tick() {}

                        @Deprecated
                        void neverCalled() {}
                    }
                    """,
            "Controller.java", """
                    @RestController
                    class Controller {
                        @GetMapping("/")
                        String index() { return ""; }
                    }
                    """,
            "Shape.java", """
                    interface Shape {
                        double area();
                        double perimeter();
                    }
                    """,
            "Circle.java", """
                    class Circle implements Shape {
                        public double area() { return 0; }
                        public double perimeter() { return 0; }
                    }
                    """,
            "Task.java", """
                    class Task implements Runnable {
                        public void run() {}
                        public void cancel() {}
                        void extra() {}
                    }
                    """,
            "Marker.java", """
                    @interface Marker {
                        String value();
                    }
                    """);

    @TempDir
    Path dir;

    @Test
    public void findsMethodsNobodyCalls() {
        assertThat(names(RuleTests.checkProject(new UnusedMethodRule(), PROJECT))).containsExactlyInAnyOrder(
                // Вызов из самого себя использованием не считается
                "Report.unusedHelper", "Report.recursive",
                // @Deprecated не делает метод точкой входа, в отличие от @Scheduled
                "Jobs.neverCalled",
                // Через интерфейс вызывают только area(); реализация perimeter() нужна, пока метод есть в интерфейсе
                "Shape.perimeter",
                // У Runnable есть только run(). Ни cancel(), ни extra() в его контракт не входят.
                "Task.cancel", "Task.extra");
    }

    @Test
    public void findsClassesNobodyRefersTo() {
        // Controller создает Spring, Marker - аннотация, вложенный Inner отдельно не перечисляется
        assertThat(names(RuleTests.checkProject(new UnusedClassRule(), PROJECT))).containsExactly("Orphan");
    }

    @Test
    public void codeReachedOnlyFromDeadCodeIsDeadToo() {
        Map<String, String> files = Map.of(
                "Main.java", "class Main { public static void main(String[] args) { new Service().run(); } }",
                "Service.java", """
                        class Service {
                            void run() { step(); }
                            void step() {}
                            void legacy() { helper(); new Formatter().format(); }
                            void helper() { deep(); }
                            private void deep() {}
                            private void lonely() {}
                        }
                        """,
                "Formatter.java", "class Formatter { void format() {} }",
                "Old.java", "class Old { void run() { new OldHelper().help(); } }",
                "OldHelper.java", "class OldHelper { void help() {} }",
                "Ping.java", "class Ping { Pong pong; }",
                "Pong.java", "class Pong { Ping ping; }");

        List<Violation> methods = RuleTests.checkProject(new UnusedMethodRule(), files);
        // lonely() без единого вызова находит правило о приватных методах, а deep() мертв из-за цепочки
        assertThat(names(methods)).containsExactlyInAnyOrder(
                "Service.legacy", "Service.helper", "Service.deep", "Formatter.format");
        assertThat(messageAbout(methods, "Service.legacy")).contains("нигде в проекте не вызывается");
        assertThat(messageAbout(methods, "Service.helper"))
                .contains("вызывается только из неиспользуемого кода (Service.legacy)");
        assertThat(messageAbout(methods, "Formatter.format")).contains("(Service.legacy)");

        List<Violation> classes = RuleTests.checkProject(new UnusedClassRule(), files);
        // Ping и Pong ссылаются только друг на друга
        assertThat(names(classes)).containsExactlyInAnyOrder("Old", "OldHelper", "Ping", "Pong");
        assertThat(messageAbout(classes, "Old")).contains("нигде в проекте не используется");
        assertThat(messageAbout(classes, "OldHelper"))
                .contains("используется только в неиспользуемых классах (Old)");
    }

    private String messageAbout(List<Violation> violations, String name) {
        return violations.stream()
                .map(Violation::message)
                .filter(message -> message.contains("'" + name + "'"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Нет находки о " + name));
    }

    @Test
    public void singleFileIsNotEnoughToJudge() {
        assertThat(RuleTests.check(new UnusedMethodRule(), "class Report { void print() {} }")).isEmpty();
        assertThat(RuleTests.check(new UnusedClassRule(), "class Report { void print() {} }")).isEmpty();
    }

    @Test
    public void classUsedOnlyByItselfIsUnused() {
        Map<String, String> files = Map.of(
                "Node.java", "class Node { Node next; static Node empty() { return new Node(); } }",
                "Main.java", "class Main { public static void main(String[] args) {} }");

        assertThat(names(RuleTests.checkProject(new UnusedClassRule(), files))).containsExactly("Node");
    }

    @Test
    public void libraryCallDoesNotKeepProjectMethodAlive() throws IOException {
        Map<String, String> files = Map.of(
                "Basket", """
                        package demo;

                        public class Basket {
                            void add(String item) {}
                            void clear() {}
                            void pay() {}
                        }
                        """,
                "Shop", """
                        package demo;

                        import java.util.ArrayList;
                        import java.util.List;

                        public class Shop {
                            public static void main(String[] args) {
                                List<String> items = new ArrayList<>();
                                items.add("x");
                                items.clear();
                                new Basket().pay();
                            }
                        }
                        """);

        // Решатель типов знает, что add() и clear() вызваны у списка, а не у корзины
        assertThat(names(checkResolved(new UnusedMethodRule(), files)))
                .containsExactlyInAnyOrder("Basket.add", "Basket.clear");

        // Явный импорт java.util.List позволяет сделать тот же вывод без решателя.
        Map<String, String> unresolved = new HashMap<>();
        files.forEach((name, code) -> unresolved.put(name + ".java", code));
        assertThat(names(RuleTests.checkProject(new UnusedMethodRule(), unresolved)))
                .containsExactlyInAnyOrder("Basket.add", "Basket.clear");

        // Для неизвестной библиотеки не переносим свойства одноимённого интерфейса JDK.
        unresolved.computeIfPresent("Shop.java", (name, code) -> code.replace("java.util.List", "vendor.List"));
        assertThat(RuleTests.checkProject(new UnusedMethodRule(), unresolved)).isEmpty();
    }

    @Test
    public void testDirectoryIsNotChecked() throws IOException {
        Path tests = Files.createDirectories(dir.resolve("src/test/java/demo"));
        Files.writeString(tests.resolve("OrderIT.java"), "package demo;\n\npublic class OrderIT extends BaseIT {}\n");
        Files.writeString(tests.resolve("BaseIT.java"), "package demo;\n\npublic class BaseIT { void prepare() {} }\n");

        List<SourceFile> sources = new FileSystemSourceLoader().load(dir).sources();

        assertThat(new UnusedClassRule().checkProject(sources)).isEmpty();
        assertThat(new UnusedMethodRule().checkProject(sources)).isEmpty();
    }

    /**
     * @param files имя класса -> исходный код; файлы кладутся в каталог пакета demo и загружаются с решателем типов
     */
    private List<Violation> checkResolved(ProjectRule rule, Map<String, String> files) throws IOException {
        Path packageDirectory = Files.createDirectories(dir.resolve("demo"));
        for (Map.Entry<String, String> file : files.entrySet()) {
            Files.writeString(packageDirectory.resolve(file.getKey() + ".java"), file.getValue());
        }
        return rule.checkProject(new FileSystemSourceLoader().load(dir).sources());
    }

    // Имя класса или метода из сообщения: оно стоит там первым в кавычках
    private List<String> names(List<Violation> violations) {
        return violations.stream()
                .map(violation -> {
                    Matcher matcher = QUOTED_NAME.matcher(violation.message());
                    return matcher.find() ? matcher.group(1) : violation.message();
                })
                .toList();
    }
}
