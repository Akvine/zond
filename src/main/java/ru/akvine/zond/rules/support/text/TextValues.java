package ru.akvine.zond.rules.support.text;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.rules.support.AssertedValues;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.InclusiveArrayBound;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ReachingDefinitions;

import java.util.Set;

/** Различает строку, сохранённый снимок ссылки и новое значение переменной после присваивания. */
public final class TextValues {
    private static final int MAX_ALIASES = 8;
    private static final Set<String> TRIM = Set.of("trim", "strip", "stripLeading", "stripTrailing");

    private TextValues() {
    }

    public static boolean same(Expression first, Expression second) {
        Expression left = reference(first);
        Expression right = reference(second);
        if (left == right) {
            return true;
        }
        if (!(left instanceof NameExpr a) || !(right instanceof NameExpr b)
                || !a.getNameAsString().equals(b.getNameAsString())) {
            return false;
        }
        Node declared = LocalTypes.findDeclaration(a).orElse(null);
        return declared != null && declared == LocalTypes.findDeclaration(b).orElse(null)
                && (InclusiveArrayBound.stable(declared) || AssertedValues.sameValue(a, b));
    }

    private static Expression reference(Expression expression) {
        Expression current = Nodes.unwrap(expression);
        for (int step = 0; step < MAX_ALIASES && current instanceof NameExpr; step++) {
            Expression initial = LocalTypes.stableLocal(current)
                    .flatMap(VariableDeclarator::getInitializer).map(Nodes::unwrap).orElse(null);
            if (!(initial instanceof NameExpr)) {
                break;
            }
            current = initial;
        }
        return current;
    }

    /** Проверка наличия подстроки переносится через trim только для сохраняемых краёв искомой строки. */
    public static boolean preserves(Expression before, Expression after, String part) {
        Expression current = after;
        for (int step = 0; step < MAX_ALIASES; step++) {
            if (same(before, current)) {
                return true;
            }
            if (part == null || part.isEmpty()) {
                return false;
            }
            Expression source = definition(current);
            if (!(source instanceof MethodCallExpr trim) || !trim.getArguments().isEmpty()
                    || trim.getScope().isEmpty() || !TRIM.contains(trim.getNameAsString())
                    || !retained(trim.getNameAsString(), part)
                    || trim.getScope().flatMap(LocalTypes::typeOf).filter("String"::equals).isEmpty()) {
                return false;
            }
            current = trim.getScope().get();
        }
        return false;
    }

    private static boolean retained(String operation, String part) {
        if (operation.equals("trim")) {
            return part.charAt(0) > ' ' && part.charAt(part.length() - 1) > ' ';
        }
        return (operation.equals("stripTrailing") || !Character.isWhitespace(part.codePointAt(0)))
                && (operation.equals("stripLeading") || !Character.isWhitespace(part.codePointBefore(part.length())));
    }

    private static Expression definition(Expression expression) {
        Expression root = LocalTypes.initialExpression(expression);
        if (!(root instanceof NameExpr name)
                || !LocalTypes.findDeclaration(name).filter(ConstantValues::isReassigned).isPresent()) {
            return root;
        }
        Node owner = Nodes.enclosingCallable(name).orElse(null);
        if (owner == null) {
            return root;
        }
        Set<Node> origins = ReachingDefinitions.of(owner).definitionsOf(name).orElse(Set.of());
        if (origins.size() == 1 && origins.iterator().next() instanceof AssignExpr assignment
                && assignment.getOperator() == AssignExpr.Operator.ASSIGN) {
            return Nodes.unwrap(assignment.getValue());
        }
        return root;
    }
}
