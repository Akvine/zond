package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.QueryTexts;

import java.util.Set;

public final class SingleRowBuilder {
    private static final Set<String> SELECT_STEPS = Set.of("from", "where", "orderBy", "join", "leftJoin", "distinct");
    private static final Set<String> INSERT_STEPS = Set.of("set", "values", "columns", "value");
    private static final int MAX_STEPS = 32;

    private SingleRowBuilder() {
    }

    public static boolean returnsRow(MethodCallExpr build) {
        if (build.getNameAsString().equals("buildExists")) {
            return true;
        }
        if (!build.getNameAsString().equals("build") || !(build.getScope().orElse(null) instanceof MethodCallExpr query)) {
            return false;
        }
        return query.getNameAsString().equals("returning") ? singleInsert(query) : aggregate(query);
    }

    private static boolean aggregate(MethodCallExpr current) {
        for (int step = 0; step < MAX_STEPS; step++) {
            if (current.getNameAsString().equals("select") && current.getArguments().size() == 1) {
                return QueryTexts.constant(current.getArgument(0))
                        .filter(projection -> SingleRowSql.returnsRow("select " + projection + " from records"))
                        .isPresent();
            }
            if (!SELECT_STEPS.contains(current.getNameAsString())
                    || !(current.getScope().orElse(null) instanceof MethodCallExpr previous)) {
                return false;
            }
            current = previous;
        }
        return false;
    }

    private static boolean singleInsert(MethodCallExpr returning) {
        Expression current = returning.getScope().orElse(null);
        boolean hasValues = false;
        boolean update = false;
        for (int step = 0; step < MAX_STEPS; step++) {
            if (current instanceof NameExpr name && LocalTypes.findDeclaration(name).orElse(null)
                    instanceof VariableDeclarator variable && !ConstantValues.isReassigned(variable)) {
                if (!onlySetsValues(variable, name)) {
                    return false;
                }
                current = variable.getInitializer().orElse(null);
                hasValues = true;
                continue;
            }
            if (!(current instanceof MethodCallExpr call)) {
                return false;
            }
            String name = call.getNameAsString();
            if (name.equals("insertInto")) {
                return hasValues;
            }
            if (INSERT_STEPS.contains(name)) {
                hasValues |= !name.equals("columns");
            } else if (name.equals("doUpdate")) {
                update = true;
            } else if (!name.equals("onConflict") || !update) {
                return false;
            }
            current = call.getScope().orElse(null);
        }
        return false;
    }

    private static boolean onlySetsValues(VariableDeclarator builder, NameExpr use) {
        Node method = Nodes.enclosingCallable(use).orElse(null);
        if (method == null) {
            return false;
        }
        boolean assigned = false;
        for (NameExpr other : method.findAll(NameExpr.class)) {
            if (other == use || !other.getNameAsString().equals(builder.getNameAsString())
                    || LocalTypes.findDeclaration(other).orElse(null) != builder) {
                continue;
            }
            if (!(other.getParentNode().orElse(null) instanceof MethodCallExpr setter)
                    || setter.getScope().orElse(null) != other || !setter.getNameAsString().equals("set")
                    || setter.getParentNode().orElse(null) instanceof MethodCallExpr) {
                return false;
            }
            assigned = true;
        }
        return assigned;
    }
}
