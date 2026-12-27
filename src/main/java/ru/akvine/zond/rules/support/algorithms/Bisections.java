package ru.akvine.zond.rules.support.algorithms;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BreakStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.WhileStmt;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PerSources;
import ru.akvine.zond.rules.support.ReachingDefinitions;
import ru.akvine.zond.rules.support.Review;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Инвариант границ для циклов двоичного поиска и поиска по монотонному предикату. */
public final class Bisections {
    private static final PerSources<List<Issue>> CACHE = new PerSources<>();

    public enum Kind {
        OVERFLOW, PROGRESS, END
    }

    public record Issue(Kind kind, Node site, String detail) {
    }

    private Bisections() {
    }

    public static void inspect(Review scan, Kind kind) {
        for (Issue issue : CACHE.get(scan.context().sources(), Bisections::issues)) {
            if (issue.kind() == kind) {
                scan.report(issue.site(), issue.detail());
            }
        }
    }

    private static List<Issue> issues(List<SourceFile> sources) {
        List<Issue> found = new ArrayList<>();
        for (SourceFile source : sources) {
            RecursiveSearch.analyze(source, found);
            for (WhileStmt loop : source.nodesOf(WhileStmt.class)) {
                analyze(loop.getCondition(), loop.getBody(), found);
            }
            for (ForStmt loop : source.nodesOf(ForStmt.class)) {
                if (loop.getUpdate().isEmpty() && loop.getCompare().isPresent()) {
                    analyze(loop.getCompare().get(), loop.getBody(), found);
                }
            }
        }
        return List.copyOf(found);
    }

    private static void analyze(Expression condition, Statement body, List<Issue> found) {
        if (!body.isBlockStmt() || !(Nodes.unwrap(condition) instanceof BinaryExpr relation)
                || !relation.getLeft().isNameExpr() || !relation.getRight().isNameExpr()) {
            return;
        }
        Midpoints.Bounds bounds = Midpoints.bounds(relation);
        if (bounds == null) {
            return;
        }
        for (Statement step : body.asBlockStmt().getStatements()) {
            if (step.isExpressionStmt() && step.asExpressionStmt().getExpression() instanceof VariableDeclarationExpr locals) {
                for (VariableDeclarator variable : locals.getVariables()) {
                    Midpoints.Formula midpoint = Midpoints.of(variable, bounds);
                    if (midpoint != null) {
                        analyzeFormula(body, bounds, midpoint, found);
                        return;
                    }
                }
            }
        }
    }

    private static void analyzeFormula(Statement body, Midpoints.Bounds bounds, Midpoints.Formula midpoint,
                                       List<Issue> found) {
        List<AssignExpr> changes = body.findAll(AssignExpr.class).stream()
                .filter(write -> write.getOperator() == AssignExpr.Operator.ASSIGN)
                .filter(write -> !Nodes.isInNestedScope(write, body))
                .filter(write -> bounds.lower(write.getTarget()) || bounds.upper(write.getTarget())).toList();
        if (changes.size() < 2 || changes.stream().noneMatch(change -> bounds.lower(change.getTarget()))
                || changes.stream().noneMatch(change -> bounds.upper(change.getTarget()))
                || changes.stream().noneMatch(change -> change.getValue().findFirst(NameExpr.class, midpoint::isPosition)
                .isPresent())) {
            return;
        }
        if (midpoint.signedSum() && !smallRange(bounds)) {
            found.add(overflow(midpoint));
        }
        if (bounds.inclusive()) {
            indexAtEnd(body, bounds, midpoint, found);
        }
        if (changes.size() != 2 || explicitStop(body, bounds)) {
            return;
        }
        for (AssignExpr change : changes) {
            boolean lower = bounds.lower(change.getTarget());
            if ((bounds.inclusive() || lower != midpoint.upper()) && midpoint.isPosition(change.getValue())
                    && change.findAncestor(IfStmt.class).filter(branch -> Nodes.isInside(branch, body)).isPresent()) {
                String reason = bounds.inclusive() ? "При равных границах"
                        : "При разнице границ в единицу";
                found.add(new Issue(Kind.PROGRESS, change, reason + " середина может совпасть с изменяемой границей. "
                        + "Проверьте округление и исключите уже проверенную позицию из дальнейшего поиска."));
                return;
            }
        }
    }

    public static Issue overflow(Midpoints.Formula midpoint) {
        return new Issue(Kind.OVERFLOW, midpoint.variable(), "Сумма границ может переполниться ещё до "
                + "деления. Для неотрицательных индексов используйте low + (high - low) / 2 или (low + high) >>> 1.");
    }

    private static boolean smallRange(Midpoints.Bounds bounds) {
        if (!(bounds.low() instanceof VariableDeclarator first) || !(bounds.high() instanceof VariableDeclarator last)) {
            return false;
        }
        Object start = first.getInitializer().map(SearchInput::literal).orElse(null);
        Object end = last.getInitializer().map(SearchInput::literal).orElse(null);
        if (!(start instanceof Long low) || !(end instanceof Long high) || low < 0 || high < low) {
            return false;
        }
        long limit = LocalTypes.typeName(first.getType()).equals("long") ? Long.MAX_VALUE : Integer.MAX_VALUE;
        return high <= limit / 2;
    }

    private static boolean explicitStop(Statement body, Midpoints.Bounds bounds) {
        if (body.findFirst(BreakStmt.class).isPresent() || body.findFirst(UnaryExpr.class,
                update -> ReachingDefinitions.isUpdate(update)
                        && (bounds.lower(update.getExpression()) || bounds.upper(update.getExpression()))).isPresent()) {
            return true;
        }
        for (IfStmt branch : body.findAll(IfStmt.class)) {
            if (branch.getThenStmt().findFirst(ReturnStmt.class).isPresent()
                    && branch.getCondition().findFirst(NameExpr.class, bounds::lower).isPresent()
                    && branch.getCondition().findFirst(NameExpr.class, bounds::upper).isPresent()) {
                return true;
            }
        }
        return false;
    }

    private static void indexAtEnd(Statement body, Midpoints.Bounds bounds, Midpoints.Formula middle, List<Issue> found) {
        if (!(bounds.high() instanceof VariableDeclarator high) || high.getInitializer().isEmpty()) {
            return;
        }
        Node method = Nodes.enclosingCallable(body).orElse(null);
        if (method == null || changedBeforeLoop(method, body, bounds)) {
            return;
        }
        Expression end = LocalTypes.initialExpression(high.getInitializer().get());
        if (end instanceof FieldAccessExpr length && length.getNameAsString().equals("length")) {
            for (ArrayAccessExpr read : body.findAll(ArrayAccessExpr.class)) {
                if (middle.isPosition(read.getIndex()) && SearchInput.same(read.getName(), length.getScope())) {
                    reportEnd(high, middle, found);
                    return;
                }
            }
        }
        if (end instanceof MethodCallExpr size && size.getNameAsString().equals("size")
                && size.getArguments().isEmpty() && size.getScope().isPresent()) {
            for (MethodCallExpr get : body.findAll(MethodCallExpr.class)) {
                if (get.getNameAsString().equals("get") && get.getArguments().size() == 1
                        && middle.isPosition(get.getArgument(0)) && get.getScope().isPresent()
                        && SearchInput.same(get.getScope().get(), size.getScope().get())
                        && LibraryTypes.matches(get.getScope().get(), Set.of("List", "ArrayList", "LinkedList"))) {
                    reportEnd(high, middle, found);
                    return;
                }
            }
        }
    }

    private static boolean changedBeforeLoop(Node method, Statement body, Midpoints.Bounds bounds) {
        if (body.getBegin().isEmpty()) {
            return true;
        }
        return method.findFirst(UnaryExpr.class, change -> ReachingDefinitions.isUpdate(change)
                && bounds.upper(change.getExpression())
                && change.getBegin().filter(at -> at.isBefore(body.getBegin().get())).isPresent()).isPresent()
                || method.findFirst(AssignExpr.class, change -> bounds.upper(change.getTarget())
                && change.getBegin().filter(at -> at.isBefore(body.getBegin().get())).isPresent()).isPresent();
    }

    private static void reportEnd(VariableDeclarator high, Midpoints.Formula middle, List<Issue> found) {
        found.add(new Issue(Kind.END, high, "Поиск включает правую границу, равную размеру контейнера. Индекс "
                + middle.variable().getNameAsString() + " может выйти за последний элемент. Проверьте начальную "
                + "границу и условие продолжения цикла."));
    }
}
