package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.UnusedClassRule;
import ru.akvine.zond.rules.codesmell.UnusedCodeRule;
import ru.akvine.zond.rules.codesmell.UnusedMethodRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class ReferenceOverloadPrecisionTest {
    private static final String APP = """
            import java.util.*;
            import java.util.function.*;
            class Dispatch {
                %s
                %s void submit(String input) {}
                %s void submit(Object input) {}
                public static void main(String[] args) {
                    %s
                }
            }
            """;

    public List<Integer> dead(String code) {
        return RuleTests.checkProject(new UnusedMethodRule(),
                        Map.of("Dispatch.java", code, "Marker.java", "@interface Marker {}"))
                .stream().map(Violation::line).toList();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Consumer<String> job = Dispatch::submit; job.accept(\"s\");",
            "Consumer<String> job; job = Dispatch::submit; job.accept(\"s\");",
            "((Consumer<String>) Dispatch::submit).accept(\"s\");",
            "List<String> values = List.of(\"s\"); values.forEach(Dispatch::submit);",
            "List<String> values = List.of(\"s\"); values.stream().distinct().forEach(Dispatch::submit);",
            "Map<Long, String> values = Map.of(2L, \"s\"); values.values().forEach(Dispatch::submit);",
            "Optional<String> value = Optional.of(\"s\"); value.ifPresent(Dispatch::submit);",
            "Consumer<String> job = args.length == 0 ? Dispatch::submit : ignored -> {}; job.accept(\"s\");"
    })
    public void resolvesParameterInAssignmentCastAndCollection(String action) {
        verifyBoth("", "static ", action, 6);
    }

    public void verifyBoth(String declarations, String modifier, String action, int unused) {
        String pub = "public " + modifier;
        String hidden = "private " + modifier;
        assertThat(dead(APP.formatted(declarations, pub, pub, action))).containsExactly(unused);
        assertThat(RuleTests.lines(new UnusedCodeRule(), APP.formatted(declarations, hidden, hidden, action)))
                .containsExactly(unused);
    }

    @Test
    public void knowsSourceInterfaceAndCallerParameter() {
        verifyBoth("interface Worker<T> { void accept(T value); }", "static ",
                "Worker<String> job = Dispatch::submit; job.accept(\"s\");", 6);
        verifyBoth("static void route(Consumer<String> handler) { handler.accept(\"s\"); }", "static ",
                "route(Dispatch::submit);", 6);
        verifyBoth("static Consumer<String> callback() { return Dispatch::submit; }", "static ",
                "callback().accept(\"s\");", 6);
        verifyBoth("static Consumer<Object> work = Dispatch::submit;", "static ",
                "work.accept(new Object());", 5);
    }

    @Test
    public void distinguishesBoundAndUnboundReceiver() {
        verifyBoth("", "", "BiConsumer<Dispatch,String> f = Dispatch::submit; f.accept(new Dispatch(), \"s\");", 6);
        verifyBoth("", "", "Dispatch d = new Dispatch(); Consumer<Object> f = d::submit; f.accept(3);", 5);
        verifyBoth("void start() { Consumer<String> job = this::submit; job.accept(\"s\"); }", "",
                "new Dispatch().start();", 6);
    }

    @Test
    public void keepsAmbiguousConversionsAndUnknownFunctionalTypes() {
        String code = APP.formatted("", "public static", "public static",
                "Consumer<Integer> job = Dispatch::submit; job.accept(1);").replace("String input", "Number input");
        // Integer подходит обоим, но Number специфичнее Object. У неизвестного типа выбор не доказан.
        assertThat(dead(code)).containsExactly(6);
        assertThat(dead(code.replace("Consumer<Integer>", "Consumer<Unknown>"))).isEmpty();
        assertThat(dead(APP.formatted("", "public static", "public static", "External.task(Dispatch::submit);")))
                .isEmpty();
    }

    @Test
    public void comparesArrayDimensionPrimitiveAndQualifiedName() {
        String base = APP.formatted("", "public static", "public static",
                "Consumer<String[]> job = Dispatch::submit; job.accept(args);");
        assertThat(dead(base.replace("String input", "String[] input"))).containsExactly(6);
        assertThat(dead(base.replace("String input", "String... input"))).containsExactly(6);
        assertThat(dead(base.replace("String input", "int input").replace("Object input", "Integer input")
                .replace("Consumer<String[]>", "IntConsumer").replace("accept(args)", "accept(1)"))).containsExactly(6);
        assertThat(dead(base.replace("String input", "java.sql.Date input").replace("Object input", "java.util.Date input")
                .replace("Consumer<String[]>", "Consumer<java.util.Date>").replace("accept(args)", "accept(null)")))
                .containsExactly(5);
    }

    @Test
    public void explicitImportWinsOverUnusedInterfaceInTheSamePackage() {
        Map<String, String> files = Map.of(
                "api/Result.java", "package api; public interface Result {}",
                "web/Result.java", "package web; public interface Result {}",
                "web/Reply.java", """
                        package web;
                        import api.Result;
                        class Reply implements Result {
                            public static void main(String[] args) { System.out.println("Result"); }
                        }
                        """);
        assertThat(RuleTests.checkProject(new UnusedClassRule(), files))
                .singleElement().satisfies(item -> assertThat(item.file().toString()).contains("web"));
    }

    @Test
    public void usingOneOperationOfAServiceDoesNotRegisterAllMethods() {
        Map<String, String> files = Map.of(
                "api/Service.java", """
                        package api;
                        public interface Service<P> {
                            String getType();
                            void notify(P payload);
                        }
                        """,
                "api/Worker.java", """
                        package api;
                        class Worker implements Service<String> {
                            @Override public String getType() { return "item"; }
                            @Override public void notify(String payload) {}
                            public static void main(String[] args) {
                                Service<String> service = new Worker();
                                System.out.println(service.getType());
                                System.out.println("notify");
                            }
                        }
                        """);
        assertThat(RuleTests.checkProject(new UnusedMethodRule(), files)).extracting(Violation::line).containsExactly(4);
    }
}
