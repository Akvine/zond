package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.IntStream;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.exceptions.LostExceptionCauseRule;
import ru.akvine.zond.rules.logical.AlwaysNullDereferenceRule;
import ru.akvine.zond.rules.logical.WriteInReadOnlyTransactionRule;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;

public class GeneratedAccuracyTest {
    private static final String HEADER = """
            import java.util.stream.IntStream;
            import java.util.Optional;
            import java.sql.*;
            class OrderRepository {
                PreparedStatement read;
                PreparedStatement write;
                public int findById(int id) {
                    try {
                        read.setInt(1, id);
                        try (ResultSet rows = read.executeQuery()) {
                            return rows.next() ? rows.getInt(1) : -1;
                        }
                    } catch (SQLException failure) {
                        throw new IllegalStateException(failure);
                    }
                }
                public void save(int value) {
                    try {
                        write.setInt(1, value);
                        write.executeUpdate();
                    } catch (SQLException failure) {
                        throw new IllegalStateException(failure);
                    }
                }
            }
            class Query {
            """;

    @TempDir
    public Path work;

    public record Mutation(Rule rule, String valid, String original, String replacement) {}

    @Test
    public void mutationsMustIntroduceExactlyTheIntendedProblem() {
        String query = program("for (int id : ids) { repository.findById(id); break; }");
        String cause = """
                class Handler {
                    public void run() {
                        try { throw new IllegalStateException(); }
                        catch (IllegalStateException ex) { throw new RuntimeException("message", ex); }
                    }
                }
                """;
        List<Mutation> cases = List.of(
                new Mutation(new RepositoryCallInLoopRule(), query, "break;", "continue;"),
                new Mutation(new RepositoryCallInLoopRule(),
                        program("IntStream.range(0, 5).limit(1).map(repository::findById).sum();"), "limit(1)", "limit(2)"),
                new Mutation(new LostExceptionCauseRule(), cause, ", ex)", ")"),
                new Mutation(new LostExceptionCauseRule(), cause, ", ex)", ", ex.getCause())"),
                new Mutation(new AlwaysNullDereferenceRule(),
                        "class Read { public int size() { String s = \"abc\"; return s.length(); } }", "\"abc\"", "null"));
        for (Mutation mutation : cases) {
            String mutant = mutation.valid().replace(mutation.original(), mutation.replacement());
            assertThat(mutant).isNotEqualTo(mutation.valid());
            assertThat(RuleTests.lines(mutation.rule(), mutation.valid())).as(mutation.valid()).isEmpty();
            assertThat(RuleTests.check(mutation.rule(), mutant)).as(mutant)
                    .extracting(Violation::ruleCode).containsExactly(mutation.rule().code());
        }
    }

    @Test
    public void repositoryNameAloneDoesNotTurnAnIdentityFunctionIntoAQuery() {
        String source = """
                @Repository class OrderRepository {
                    public int findById(int id) { return id; }
                }
                class Query {
                    public void load(OrderRepository repository, int[] ids) {
                        for (int id : ids) { repository.findById(id); }
                        java.util.Arrays.stream(ids).map(repository::findById).sum();
                    }
                }
                """;
        assertThat(scan(source)).isEmpty();
    }

    public static String program(String body) {
        return HEADER + "public void load(OrderRepository repository, int[] ids) {\n" + body + "\n}\n}";
    }

    public static List<Violation> scan(String code) {
        return RuleTests.check(new RepositoryCallInLoopRule(), code);
    }

    @Test
    public void formattingRenamingInliningAndStreamConversionPreserveTheOperations() {
        String both = "int value = repository.findById(id); repository.save(value);";
        for (String code : List.of(
                "for (int id : ids) { " + both + " }",
                "for (int id : ids) { " + both.replace("; ", ";\n") + " }",
                "for (int id : ids) { " + both.replace("value", "renamed") + " }",
                "for (int id : ids) { repository.save(repository.findById(id)); }",
                "IntStream.of(ids).forEach(id -> { " + both + " });")) {
            assertThat(scan(program(code))).as(code).extracting(issue ->
                    issue.message().contains("repository.save") ? "write" : "read")
                    .containsExactlyInAnyOrder("read", "write");
        }
    }

    @Test
    public void exceptionTranslatorDistinguishesTheNullBranchFromExplicitUnwrapping() {
        String source = """
                class Translator {
                    public void call(Runnable operation) {
                        try {
                            operation.run();
                        } catch (RuntimeException ex) {
                            Throwable alias = ex;
                            if (alias.getCause() != null) {
                                throw new IllegalStateException(ex.getCause());
                            }
                            throw new IllegalStateException(%s);
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(new LostExceptionCauseRule(), source.formatted("ex.getCause()"))).containsExactly(10);
        assertThat(RuleTests.lines(new LostExceptionCauseRule(), source.formatted("ex"))).isEmpty();
    }

    @Test
    public void readOnlyTransactionKeepsBothIndependentWrites() {
        String program = """
                class Service {
                    OrderRepository repository;
                    @Transactional(readOnly = true)
                    public void update(Order order) {
                        repository.save(order); repository.delete(order);
                    }
                }
                """;
        List<Violation> issues = RuleTests.check(new WriteInReadOnlyTransactionRule(), program);
        assertThat(issues).extracting(Violation::line).containsExactly(5, 5);
        assertThat(issues).extracting(issue -> issue.evidence().column()).doesNotHaveDuplicates();
    }

    @Test
    public void emptyAndPresentOptionalsDoNotScheduleUnusedCallbacks() {
        String code = program("""
                for (int id : ids) {
                    Optional.of(id).orElseGet(() -> repository.findById(id));
                    Optional.<Integer>empty().ifPresent(value -> repository.save(value));
                    Optional.of(id).orElse(repository.findById(id));
                    Optional.<Integer>empty().orElseGet(() -> repository.findById(id));
                }
                """);
        assertThat(scan(code)).hasSize(2);
    }

    @Test
    public void streamCardinalityAgreesWithJvmFor150Combinations() {
        Map<Integer, Boolean> expected = new LinkedHashMap<>();
        Map<Integer, String> operations = new LinkedHashMap<>();
        StringBuilder input = new StringBuilder(HEADER);
        int line = (int) HEADER.lines().count();
        for (int count = 0; count <= 5; count++) {
            for (int skip = 0; skip <= 4; skip++) {
                for (int limit = 0; limit <= 4; limit++) {
                    int[] calls = {0};
                    IntStream.range(0, count).skip(skip).limit(limit).map(id -> {
                        calls[0]++;
                        return id;
                    }).sum();
                    String operation = "IntStream.range(0, " + count + ").skip(" + skip + ").limit(" + limit
                            + ").map(repository::findById).sum();";
                    operations.put(++line, operation);
                    expected.put(line, calls[0] > 1);
                    input.append("public void test").append(line).append("(OrderRepository repository) { ")
                            .append(operation).append(" }\n");
                }
            }
        }
        String source = input.append("}\n").toString();
        List<Integer> actual = scan(source).stream().map(Violation::line).toList();
        List<Integer> matches = new ArrayList<>();
        expected.forEach((location, repeated) -> {
            if (repeated) {
                matches.add(location);
            }
            if (actual.contains(location) != repeated) {
                String operation = operations.get(location);
                String sample = program(operation);
                Predicate<String> mismatch = candidate -> candidate.contains(operation) && compiles(candidate)
                        && scan(candidate).isEmpty() == repeated;
                if (mismatch.test(sample)) {
                    CounterexampleReducer.Result reduced = new CounterexampleReducer().reduce(sample, mismatch, 30);
                    throw new AssertionError("Расхождение с JVM. Пример сохранён в "
                            + CounterexampleReducer.save("StreamCardinality", reduced));
                }
                throw new AssertionError("Расхождение в общем классе. Операция " + operation);
            }
        });
        assertThat(actual).containsExactlyInAnyOrderElementsOf(matches);
    }

    public boolean compiles(String program) {
        try {
            Path file = Files.writeString(work.resolve("Query.java"), program);
            return ToolProvider.getSystemJavaCompiler().run(null, OutputStream.nullOutputStream(),
                    OutputStream.nullOutputStream(), "-proc:none", "-d", work.toString(), file.toString()) == 0;
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    @Test
    public void reducerKeepsCompilableWitnessAndChecksBudget() {
        String failing = """
                interface OrderRepository {
                    public int findById(int id);
                    public void save(int value);
                }
                class Query {
                    public void unrelated() {}
                    public void load(OrderRepository repository, int[] ids) {
                        int unused = 0;
                        for (int id : ids) { repository.findById(id); }
                    }
                }
                """;
        Predicate<String> reproduces = code -> code.contains("repository.findById") && compiles(code)
                && scan(code).size() == 1;
        CounterexampleReducer tool = new CounterexampleReducer();
        CounterexampleReducer.Result result = tool.reduce(failing, reproduces, 48);
        assertThat(result.exhausted()).isFalse();
        assertThat(result.source()).doesNotContain("unrelated", "unused", "void save");
        assertThat(reproduces.test(result.source())).isTrue();
        assertThat(tool.reduce(failing, reproduces, 1).exhausted()).isTrue();
        assertThatThrownBy(() -> tool.reduce(failing, code -> false, 1)).isInstanceOf(IllegalArgumentException.class);
    }
}
