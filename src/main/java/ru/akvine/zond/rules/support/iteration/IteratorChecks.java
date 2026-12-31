package ru.akvine.zond.rules.support.iteration;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BreakStmt;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.stmt.WhileStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PerSources;
import ru.akvine.zond.rules.support.Review;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Общая модель продвижения и разрешённых операций для Iterator, ListIterator и Enumeration. */
public final class IteratorChecks {
    public enum Kind {
        NEXT("NoSuchElementException", "Элемент может отсутствовать. Проверьте hasNext() после последнего продвижения."),
        PREVIOUS("NoSuchElementException", "Предыдущего элемента может не быть. Проверьте hasPrevious() для этой позиции."),
        STATE("IllegalStateException", "Сначала получите элемент через next() или previous(). После remove() или add() "
                + "право изменить последний элемент сбрасывается."),
        UNSUPPORTED("UnsupportedOperationException", "Итератор этого представления не поддерживает запрошенное изменение."),
        INVALIDATED("ConcurrentModificationException", "После создания итератора исходная коллекция могла структурно "
                + "измениться. Изменяйте её через тот же итератор либо создайте итератор заново."),
        POSITION("IndexOutOfBoundsException", "Начальная позиция ListIterator должна быть от нуля до размера списка включительно."),
        ENUMERATION("NoSuchElementException", "Перед следующим nextElement() проверьте hasMoreElements()."),
        RESTART("", "Условие и тело цикла создают независимые итераторы с начала коллекции. "
                + "Сохраните итератор до цикла либо используйте for-each.");

        private final String failure;
        private final String detail;

        private Kind(String failure, String detail) {
            this.failure = failure;
            this.detail = detail;
        }

        public String message() {
            return failure.isEmpty() ? detail : detail + " Возможен " + failure + ".";
        }
    }

    public record Problem(Kind kind, MethodCallExpr call) {
    }

    private static final PerSources<Map<SourceFile, List<Problem>>> INDEX = new PerSources<>();
    private static final Set<String> MOVEMENT = Set.of("next", "previous", "nextElement", "forEachRemaining");
    private static final Set<String> MUTATION = Set.of("remove", "set", "add");

    private IteratorChecks() {
    }

    public static void inspect(Review scan, Kind kind) {
        List<SourceFile> sources = scan.context().sources();
        Map<SourceFile, List<Problem>> problems = index(sources);
        for (SourceFile source : sources) {
            for (Problem problem : problems.getOrDefault(source, List.of())) {
                if (problem.kind() == kind) {
                    scan.reportAt(problem.call().getName(), kind.message());
                }
            }
        }
    }

    public static Map<SourceFile, List<Problem>> index(List<SourceFile> sources) {
        return INDEX.get(sources, files -> {
            Map<SourceFile, List<Problem>> problems = new IdentityHashMap<>();
            for (SourceFile file : files) {
                List<Problem> findings = collect(file, files);
                if (!findings.isEmpty()) {
                    problems.put(file, findings);
                }
            }
            return Collections.unmodifiableMap(problems);
        });
    }

    public static List<Problem> of(SourceFile source) {
        return index(List.of(source)).getOrDefault(source, List.of());
    }

    public static List<Problem> collect(SourceFile source, List<SourceFile> sources) {
        List<MethodCallExpr> calls = source.nodesOf(MethodCallExpr.class);
        Set<Node> affected = Collections.newSetFromMap(new IdentityHashMap<>());
        for (MethodCallExpr call : calls) {
            if (candidate(call)) {
                affected.add(Nodes.enclosingCallable(call).orElse(source.unit()));
            }
        }
        if (affected.isEmpty()) {
            return List.of();
        }
        List<MethodCallExpr> operations = calls.stream()
                .filter(call -> call.getEnd().isPresent() && (candidate(call) || ListEffects.potential(call)))
                .filter(call -> affected.contains(Nodes.enclosingCallable(call).orElse(source.unit())))
                .sorted(Comparator.comparing(call -> call.getEnd().orElseThrow())).toList();
        IterationHistory history = new IterationHistory(new ListEffects(sources));
        List<Problem> findings = new ArrayList<>();
        for (MethodCallExpr call : operations) {
            Kind result = check(history, call);
            if (result != null && !handled(call, result)
                    && Nodes.enclosingCallable(call).filter(owner -> ConstantValues.isUnreachable(call, owner)).isEmpty()) {
                findings.add(new Problem(result, call));
            }
        }
        return List.copyOf(findings);
    }

    private static boolean candidate(MethodCallExpr call) {
        String name = call.getNameAsString();
        return MOVEMENT.contains(name) || name.equals("iterator") || name.equals("listIterator")
                || name.equals("descendingIterator") || name.equals("emptyIterator") || name.equals("emptyListIterator");
    }

    private static Kind check(IterationHistory history, MethodCallExpr call) {
        String method = call.getNameAsString();
        if (method.equals("listIterator") && call.getArguments().size() == 1) {
            IterationCursor cursor = IterationCursor.find(call);
            return cursor != null && history.invalidPosition(cursor, call) ? Kind.POSITION : null;
        }
        Expression scope = call.getScope().orElse(null);
        if (scope != null && (MOVEMENT.contains(method) || MUTATION.contains(method)) && arity(call)) {
            IterationCursor cursor = IterationCursor.find(scope);
            if (cursor != null && cursor.accepts(method)) {
                Kind problem = history.check(cursor, call);
                if (method.equals("next") && restarts(cursor, call)) {
                    return Kind.RESTART;
                }
                return problem;
            }
        }
        if (ListEffects.potential(call)) {
            history.recordWrite(call);
        }
        return null;
    }

    private static boolean arity(MethodCallExpr call) {
        return switch (call.getNameAsString()) {
            case "forEachRemaining", "set", "add" -> call.getArguments().size() == 1;
            default -> call.getArguments().isEmpty();
        };
    }

    private static boolean restarts(IterationCursor cursor, MethodCallExpr use) {
        if (cursor.view() == null || cursor.creation() == null
                || Nodes.unwrap(use.getScope().orElseThrow()) != cursor.creation()) {
            return false;
        }
        Node loop = Nodes.enclosingLoop(use).orElse(null);
        Expression condition;
        if (loop instanceof WhileStmt repeat) {
            condition = repeat.getCondition();
        } else if (loop instanceof ForStmt repeat && repeat.getCompare().isPresent() && repeat.getUpdate().isEmpty()) {
            condition = repeat.getCompare().get();
        } else {
            return false;
        }
        if (!(Nodes.unwrap(condition) instanceof MethodCallExpr test) || !test.getNameAsString().equals("hasNext")
                || test.getScope().isEmpty() || !IterationGuards.sameFreshStart(cursor, test.getScope().get())) {
            return false;
        }
        return loop.findFirst(BreakStmt.class).isEmpty() && loop.findFirst(ReturnStmt.class).isEmpty()
                && loop.findFirst(MethodCallExpr.class, change -> IterationHistory.writes(change)
                        && change.getScope().isPresent()
                        && cursor.view().same(IterationView.of(change.getScope().get()))).isEmpty();
    }

    private static boolean handled(MethodCallExpr use, Kind kind) {
        if (kind.failure.isEmpty()) {
            return false;
        }
        for (Node node = use; node != null; node = node.getParentNode().orElse(null)) {
            if (node instanceof TryStmt statement && Nodes.isInside(use, statement.getTryBlock())) {
                for (CatchClause block : statement.getCatchClauses()) {
                    if (block.getParameter().getType().findFirst(ClassOrInterfaceType.class,
                            type -> type.getNameAsString().equals(kind.failure)).isPresent()) {
                        return true;
                    }
                }
            }
            if (node instanceof LambdaExpr lambda) {
                return lambda.getParentNode().filter(MethodCallExpr.class::isInstance)
                        .map(MethodCallExpr.class::cast)
                        .filter(call -> call.getNameAsString().equals("assertThrows")
                                || call.getNameAsString().equals("assertThrowsExactly")).isPresent();
            }
            if (node instanceof CallableDeclaration<?>) {
                break;
            }
        }
        return false;
    }
}
