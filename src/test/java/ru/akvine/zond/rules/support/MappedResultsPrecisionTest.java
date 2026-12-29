package ru.akvine.zond.rules.support;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.Range;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.resolution.types.ResolvedType;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.loaders.ParserSession;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class MappedResultsPrecisionTest {
    private static final String SOURCE = """
            import java.util.*;
            import java.util.stream.*;
            import java.util.concurrent.*;
            import java.math.BigDecimal;
            import java.time.LocalDate;
            import java.time.chrono.ChronoLocalDate;
            class Study {
                public interface Named<T> { T getId(); }
                public enum Category implements Named<String> {
                    FIRST, SECOND;
                    @Override public String getId(){ return name(); }
                    public int code(){ return ordinal(); }
                }
                public record Word(String text) {}
                public static class Label<T> {
                    private final T title;
                    public Label(T title) { this.title=title; }
                    public T title(){ return title; }
                    public List<T> titles(){ return List.of(title); }
                    public Label<T> copy(){ return this; }
                }
                public static Stream<String> parts(String text) { return Stream.of(text); }
                public static Optional<String> valid(String text) { return Optional.of(text); }
                public void accept(Object text) {}
                public void numbers(List<Number> values) {}
                public Set<CharSequence> ids(Set<Category> values) {
                    return values.stream().map(Category::getId).collect(Collectors.toSet());
                }
                public void derived(Map<String, Integer> items, List<List<String>> rows,
                                    List<java.lang.ref.WeakReference<String>> refs, List<Collection<Integer>> groups) {
                    accept(items.entrySet().stream().map(Map.Entry::getValue).collect(Collectors.toList()));
                    accept(items.entrySet().stream().map(Map.Entry::getKey).findFirst().orElse(""));
                    accept(rows.stream().flatMap(List::stream).collect(Collectors.toList()));
                    accept(groups.stream().flatMap(Collection::stream).sorted().toList());
                    accept(refs.stream().map(java.lang.ref.WeakReference::get).filter(Objects::nonNull).toList());
                    accept(Optional.of("true").map(Boolean::parseBoolean).orElse(false));
                }
                public static class Mapper {
                    public long size(Object value) { return 1L; }
                    public int size(String value) { return value.length(); }
                    public Short choose(Number value) { return 1; }
                    public Float choose(Object value) { return 2f; }
                    public CompletableFuture<Integer> measure(String value) {
                        return CompletableFuture.completedFuture(value.length());
                    }
                }
                public void covariant(List<LocalDate> dates, LocalDate today) {
                    accept(dates.stream().map(LocalDate::getChronology).filter(Objects::nonNull).limit(4).toList());
                    accept(dates.stream().map(ChronoLocalDate::getChronology).filter(Objects::nonNull).toList());
                    accept(Optional.of(today).map(LocalDate::getChronology).orElseThrow());
                    accept(Optional.of(today).map(ChronoLocalDate::getChronology).orElseThrow());
                    accept(CompletableFuture.completedFuture(today).thenApply(LocalDate::getChronology).join());
                }
                public void async(Mapper mapper, List<String> names, List<Label<String>> labels,
                                  CompletionStage<String> stage, Executor executor) {
                    accept(names.stream().map(String::getBytes).toList());
                    accept(names.stream().map(BigDecimal::new).skip(1).distinct().findFirst().orElseThrow());
                    accept(names.stream().map(StringBuilder::new).limit(2).toList());
                    accept(names.stream().map(mapper::size).filter(Objects::nonNull).findAny().get());
                    accept(names.stream().map(mapper::size).map(mapper::choose).toList());
                    accept(Optional.of("abc").map(String::getBytes).get());
                    accept(Optional.of("abc").map(mapper::size).filter(Objects::nonNull).stream().toList());
                    accept(labels.stream().map(Label::titles).toList());
                    accept(labels.stream().map(Label::copy).toList());
                    accept(labels.stream().map(Label::titles).map(List::iterator).toList());
                    accept(CompletableFuture.completedFuture("a").thenApply(String::isBlank).join());
                    accept(CompletableFuture.completedFuture("a").thenApply(String::getBytes).join());
                    accept(CompletableFuture.completedFuture("a").thenApply(mapper::size)
                            .thenApply(Object::toString).join());
                    accept(stage.thenApplyAsync(mapper::size, executor).toCompletableFuture().join());
                    accept(stage.thenCompose(mapper::measure).toCompletableFuture().join());
                    accept(stage.thenComposeAsync(mapper::measure, executor).toCompletableFuture().getNow(0));
                }
                public void work(Set<Category> values, List<Word> words, List<Label<String>> labels, List<String> names) {
                    accept(values.stream().map(Category::getId).collect(Collectors.toSet()));
                    accept(values.stream().map(Category::getId).distinct().findFirst().orElse(""));
                    accept(values.stream().map(Category::code).toList());
                    accept(words.stream().map(Word::text).limit(10).toList());
                    accept(labels.stream().map(Label::title).toList());
                    accept(names.stream().map(String::length).toList());
                    accept(names.stream().map(String::trim).toList());
                    accept(names.stream().map(Integer::parseInt).toList());
                    accept(Optional.of("abc").map(String::length).get());
                    accept(values.stream().map(v -> v.getId()).toList());
                    Set<Object> wider = values.stream().map(Category::getId).collect(Collectors.toSet());
                    Collection<CharSequence> titles = values.stream().map(Category::getId)
                            .collect(Collectors.toUnmodifiableSet());
                    wider = names.stream().map(String::trim).collect(Collectors.toSet());
                    accept(values.stream().map(Category::code).collect(Collectors.toList()));
                    accept(values.stream().map(Category::code).collect(Collectors.<Number>toList()));
                    numbers(names.stream().map(String::length).collect(Collectors.toUnmodifiableList()));
                    accept(names.stream().flatMap(Study::parts).toList());
                    accept(Optional.of("abc").flatMap(Study::valid).get());
                    accept(names.stream().<Number>map(String::length).toList());
                }
            }
            """;
    private static Map<Range, String> expected;

    public enum Visit {
        DIRECT, DECLARATIONS, EXPRESSIONS, REVERSE_DECLARATIONS, REVERSE_EXPRESSIONS
    }

    @BeforeAll
    public static void compile() throws IOException {
        expected = JavacInvocationTypes.of(SOURCE);
    }

    public CompilationUnit parse(String code) {
        ReflectionTypeSolver resolver = new ReflectionTypeSolver();
        ParserConfiguration configuration = new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21)
                .setSymbolResolver(new JavaSymbolSolver(resolver));
        CompilationUnit unit = new JavaParser(configuration).parse(code).getResult().orElseThrow();
        unit.setData(FileSystemSourceLoader.TYPE_SOLVER, resolver);
        return unit;
    }

    @ParameterizedTest
    @EnumSource(Visit.class)
    public void pipelinesAgreeWithJavacInEveryVisitOrder(Visit order) {
        ParserSession.run(() -> {
            List<MethodCallExpr> calls = parse(SOURCE).findAll(MethodCallExpr.class);
            switch (order) {
                case DIRECT -> { }
                case DECLARATIONS -> calls.forEach(Types::bytecodeMethod);
                case EXPRESSIONS -> calls.forEach(Types::resolve);
                case REVERSE_DECLARATIONS -> calls.reversed().forEach(Types::bytecodeMethod);
                case REVERSE_EXPRESSIONS -> calls.reversed().forEach(Types::resolve);
            }
            List<String> differences = new ArrayList<>();
            int checked = 0;
            for (MethodCallExpr call : calls) {
                if (call.getScope().filter(Expression::isMethodCallExpr).isEmpty() && !call.getNameAsString().startsWith("then")) {
                    continue;
                }
                Range range = call.getRange().orElseThrow();
                String actual = Types.resolve(call).map(ResolvedType::describe).orElse("?").replace(", ", ",");
                String compiled = expected.get(range);
                if (!actual.equals(compiled)) {
                    differences.add(call + " -> " + actual + " (javac " + compiled + ")");
                }
                checked++;
            }
            assertThat(checked).isGreaterThanOrEqualTo(108);
            assertThat(differences).isEmpty();
            return null;
        });
    }

    @Test
    public void unrelatedCollectAndCustomCollectorAreNotJdkContracts() {
        ParserSession.run(() -> {
            CompilationUnit unit = parse("""
                    import java.util.*;
                    import java.util.stream.*;
                    class Study {
                        public static class Custom {
                            public static Collector<Integer, ?, Set<String>> toSet() {
                                return Collectors.mapping(Object::toString, Collectors.toSet());
                            }
                            public Object collect(Object input) { return input; }
                        }
                        public void test(List<Integer> items, Custom custom) {
                            custom.collect(Collectors.toSet());
                            items.stream().collect(Custom.toSet());
                        }
                    }
                    """);
            List<MethodCallExpr> calls = unit.findAll(MethodCallExpr.class,
                    method -> method.getNameAsString().equals("collect"));
            assertThat(calls).hasSize(2).allMatch(call -> CollectedResults.of(call).isEmpty());
            return null;
        });
    }
}
