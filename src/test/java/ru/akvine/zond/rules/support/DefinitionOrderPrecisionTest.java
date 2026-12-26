package ru.akvine.zond.rules.support;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.NameExpr;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class DefinitionOrderPrecisionTest {
    @Test
    public void visitsAlternativesInControlFlowOrderAndPreservesIdenticalAssignments() {
        MethodDeclaration method = parse("""
                int number;
                if (flag) {
                    number = load();
                } else {
                    number = load();
                }
                return number;
                """);
        Set<Node> sites = definitions(method);
        List<AssignExpr> statements = method.findAll(AssignExpr.class);
        assertThat(statements.getFirst()).isEqualTo(statements.getLast());
        assertThat(sites).hasSize(2);
        List<Node> ordered = List.copyOf(sites);
        assertThat(ordered.getFirst()).isSameAs(statements.getFirst());
        assertThat(ordered.getLast()).isSameAs(statements.getLast());
        assertThat(sites.contains(statements.getFirst().clone())).isFalse();
        assertThatThrownBy(sites::clear).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    public void switchRetainsEveryAssignmentInTheOrderOfTheArms() {
        String cases = IntStream.range(0, 40)
                .mapToObj(index -> "case " + index + ": number = " + index + "; break;")
                .collect(Collectors.joining("\n"));
        MethodDeclaration method = parse("""
                int number;
                switch (value) {
                    %s
                    default: number = -1;
                }
                return number;
                """.formatted(cases));
        List<AssignExpr> statements = method.findAll(AssignExpr.class);
        Set<Node> sites = definitions(method);
        assertThat(sites).hasSize(41);
        assertThat(List.copyOf(sites)).containsExactlyElementsOf(statements);
        assertThat(sites.contains(statements.getLast().clone())).isFalse();
    }

    @Test
    public void mergingLoopBackEdgesNeverDuplicatesTheSameWrite() {
        MethodDeclaration method = parse("""
                int number = 0;
                while (flag) {
                    number += load();
                    if (number > 1) {
                        continue;
                    }
                    number += load();
                }
                return number;
                """);
        Set<Node> sites = definitions(method);
        assertThat(sites).hasSize(3);
        assertThat(sites).extracting(site -> site.getBegin().orElseThrow().line).containsExactly(2, 4, 8);
    }

    @Test
    public void finallyPreservesOnlyAssignmentsOnReturningPaths() {
        MethodDeclaration method = parse("""
                int number = 0;
                try {
                    if (flag) {
                        number = 1;
                        throw new IllegalStateException();
                    }
                    number = 2;
                } finally {
                    if (value > 0) {
                        number = 3;
                    }
                }
                return number;
                """);
        // Сначала рассматриваем выполненную ветку if в finally, затем пропуск этой ветки.
        assertThat(definitions(method)).extracting(this::value).containsExactly("3", "2");
    }

    @Test
    public void doWhileAndEndlessForRunTheBodyBeforeAnyNormalExit() {
        assertOnlyWrite("""
                int number = 1;
                do {
                    number = 2;
                } while (flag);
                return number;
                """, "2");
        assertOnlyWrite("""
                int number = 1;
                for (;;) {
                    number = 2;
                    if (flag) {
                        break;
                    }
                }
                return number;
                """, "2");
    }

    @Test
    public void respectsConditionsThatPreventOrRequireASideEffect() {
        assertOnlyWrite("""
                int number;
                number = 1;
                while ("never".isEmpty()) {
                    number = 2;
                }
                return number;
                """, "1");
        assertOnlyWrite("""
                int number;
                number = 1;
                boolean check = true || (number = 2) > 0;
                return number;
                """, "1");
        assertOnlyWrite("""
                int number;
                number = 1;
                boolean check = true && (number = 2) > 0;
                return number;
                """, "2");
    }

    @Test
    public void assertionsCanBeDisabledAndTheDetailIsNotOnTheNormalPath() {
        MethodDeclaration method = parse("""
                int number;
                number = 1;
                assert (number = value) > 0 : (number = 3);
                return number;
                """);
        assertThat(definitions(method)).extracting(this::value).containsExactly("1", "value");
    }

    @Test
    public void knownCaseFallsThroughWithoutMergingTheStateBeforeTheSwitchAgain() {
        assertOnlyWrite("""
                int number;
                number = 1;
                switch ("ABC".length()) {
                    case 3: number = 2;
                    case 4: break;
                    default: number = 3;
                }
                return number;
                """, "2");
    }

    @Test
    public void switchExpressionsOnlyPassExecutedArmsAndYieldPathsToTheContinuation() {
        assertOnlyWrite("""
                int number;
                number = 1;
                int result = switch (value) {
                    case 1 -> { number = 2; yield 5; }
                    default -> throw new IllegalStateException();
                };
                return number;
                """, "2");
        assertOnlyWrite("""
                int number;
                number = 1;
                int result = switch ("ABC".length()) {
                    case 3 -> (number = 2);
                    default -> (number = 3);
                };
                return number;
                """, "2");
    }

    @Test
    public void appliesFinallyOnBreakAndContinuePaths() {
        assertOnlyWrite("""
                int number = 0;
                while (true) {
                    try {
                        number = 1;
                        break;
                    } finally {
                        number = 2;
                    }
                }
                return number;
                """, "2");
        assertOnlyWrite("""
                int number = 0;
                do {
                    try {
                        number = 1;
                        continue;
                    } finally {
                        number = 2;
                    }
                } while (false);
                return number;
                """, "2");
    }

    @Test
    public void labelledBreakExitsTheRightScope() {
        assertOnlyWrite("""
                int number;
                number = 1;
                done: {
                    for (;;) {
                        number = 2;
                        break done;
                    }
                    number = 3;
                }
                return number;
                """, "2");
    }

    private void assertOnlyWrite(String body, String expected) {
        MethodDeclaration method = parse(body);
        assertThat(definitions(method)).extracting(this::value).as(body).containsExactly(expected);
        NameExpr use = returnedName(method);
        Set<Node> sites = ReachingDefinitions.forLocalWrites(method, Set.of("number"))
                .definitionsOf(use).orElseThrow();
        assertThat(sites).extracting(this::value).as(body).containsExactly(expected);
    }

    private String value(Node write) {
        return write instanceof AssignExpr assignment ? assignment.getValue().toString() : write.toString();
    }

    private NameExpr returnedName(MethodDeclaration method) {
        return method.getBody().orElseThrow().getStatements().getLast().orElseThrow()
                .asReturnStmt().getExpression().orElseThrow().asNameExpr();
    }

    private MethodDeclaration parse(String body) {
        ParserConfiguration configuration = new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21);
        return new JavaParser(configuration).parseMethodDeclaration("public int test(boolean flag, int value) {\n" + body + "}")
                .getResult().orElseThrow();
    }

    private Set<Node> definitions(MethodDeclaration method) {
        NameExpr usage = returnedName(method);
        return ReachingDefinitions.of(method).definitionsOf(usage).orElseThrow();
    }
}
