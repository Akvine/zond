package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.IterationUse;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Map;
import java.util.Set;

/** Передача номера страницы или ключа последней сущности обратно в тот же запрос. */
public record ContextCursor(MethodCallExpr site, OffsetProgress progress, Map<Node, Expression> arguments) {
    private static final Set<String> VIEWS = Set.of("getContent", "stream", "sequential", "toList", "iterator");

    public Expression actual(Expression value) {
        Expression current = LocalTypes.initialExpression(value);
        for (int step = 0; step < 6 && !arguments.isEmpty(); step++) {
            Node declaration = LocalTypes.findDeclaration(current).orElse(current);
            Expression next = arguments.get(declaration);
            if (next == null) {
                break;
            }
            current = LocalTypes.initialExpression(next);
        }
        return current;
    }

    public Node advancing(Expression input, boolean page) {
        Expression value = actual(input);
        if (!page) {
            OffsetProgress.Evidence moving = progress.evidence(new PageOffset(site, value, "", false), arguments);
            if (moving != null && Nodes.isInside(site, moving.loop())) {
                return moving.loop();
            }
        }
        Node variable = LocalTypes.findDeclaration(value).orElse(null);
        Node loop = Loops.enclosingIteration(site).orElse(null);
        if (variable == null || loop == null || Nodes.isInside(variable, loop) || IterationBounds.isSmallIteration(loop)
                || IterationUse.small(site) || Loops.endsIteration(site)) {
            return null;
        }
        boolean found = false;
        for (AssignExpr write : loop.findAll(AssignExpr.class)) {
            if (LocalTypes.findDeclaration(write.getTarget()).orElse(null) != variable
                    || Nodes.isInNestedScope(write, loop) || ConstantValues.isUnreachable(write, loop)
                    || Branches.areExclusive(write, site)) {
                continue;
            }
            Expression next = LocalTypes.initialExpression(write.getValue());
            if (page ? !nextPage(next, variable) : !key(next)) {
                return null;
            }
            found = true;
        }
        return found ? loop : null;
    }

    public boolean nextPage(Expression value, Node variable) {
        if (!(value instanceof MethodCallExpr call)) {
            return false;
        }
        PageOffset offset = PageOffset.of(call);
        if (offset == null) {
            return false;
        }
        if (!offset.next()) {
            OffsetProgress.Evidence moving = progress.evidence(offset, arguments);
            return moving != null && Nodes.isInside(site, moving.loop());
        }
        return LocalTypes.aliasRoot(offset.value()).orElse(null) == variable || result(offset.value(), site);
    }

    public boolean key(Expression input) {
        Expression current = input;
        for (int step = 0; step < 6; step++) {
            current = LocalTypes.initialExpression(current);
            if (current.isFieldAccessExpr()) {
                current = current.asFieldAccessExpr().getScope();
                continue;
            }
            if (!(current instanceof MethodCallExpr call) || call.getScope().isEmpty()) {
                return false;
            }
            Expression parent = call.getScope().get();
            if (Evidence.named(call, "getLast", "getFirst", "get", "positionAt", "getKeysetScrollPosition")
                    && result(parent, site)) {
                return true;
            }
            if (!call.getArguments().isEmpty()) {
                return false;
            }
            current = parent;
        }
        return false;
    }

    public static boolean result(Expression input, MethodCallExpr read) {
        Expression current = input;
        for (int step = 0; step < 12; step++) {
            current = LocalTypes.initialExpression(current);
            if (current == read) {
                return true;
            }
            if (!(current instanceof MethodCallExpr call) || call.getScope().isEmpty()
                    || !VIEWS.contains(call.getNameAsString())) {
                return false;
            }
            current = call.getScope().get();
        }
        return false;
    }
}
