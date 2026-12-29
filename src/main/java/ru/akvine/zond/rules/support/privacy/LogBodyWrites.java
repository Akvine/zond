package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.DirectProperties;
import ru.akvine.zond.rules.support.LineBreakGuards;
import ru.akvine.zond.rules.support.LineBreakPattern;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loggers;
import ru.akvine.zond.rules.support.Nodes;

/** Проверка DTO относится к состоянию на входе. После записи через объект или его псевдоним нужна новая проверка. */
public final class LogBodyWrites {
    private LogBodyWrites() {
    }

    public static boolean unchanged(Parameter root, Expression observation, MethodDeclaration method) {
        for (AssignExpr assign : method.findAll(AssignExpr.class)) {
            if (before(assign, observation) && belongs(assign.getTarget(), root)) {
                return false;
            }
        }
        for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
            if (!before(call, observation) || Loggers.isLogCall(call)) {
                continue;
            }
            if (call.getScope().isPresent() && belongs(call.getScope().get(), root)
                    && !readOnly(call) && !safeSetter(call)) {
                return false;
            }
            for (Expression argument : call.getArguments()) {
                if (belongs(argument, root) && !LocalTypes.typeOf(argument).filter("String"::equals).isPresent()) {
                    return false;
                }
            }
        }
        return true;
    }

    public static boolean before(Node write, Expression read) {
        if (write.getEnd().isEmpty() || read.getBegin().isEmpty() || Branches.areExclusive(write, read)) {
            return false;
        }
        if (write.getEnd().get().isBefore(read.getBegin().get())) {
            return true;
        }
        return Nodes.enclosingLoop(read).filter(loop -> Nodes.isInside(write, loop)).isPresent();
    }

    public static boolean belongs(Expression value, Parameter root) {
        Expression current = value;
        for (int step = 0; step < 8; step++) {
            current = LocalTypes.initialExpression(current);
            if (current instanceof MethodCallExpr call && call.getScope().isPresent() && call.getArguments().isEmpty()) {
                current = call.getScope().get();
            } else if (current.isFieldAccessExpr()) {
                current = current.asFieldAccessExpr().getScope();
            } else if (current.isCastExpr()) {
                current = current.asCastExpr().getExpression();
            } else {
                return LocalTypes.findDeclaration(current).orElse(null) == root;
            }
        }
        return false;
    }

    public static boolean readOnly(MethodCallExpr call) {
        if (!call.getArguments().isEmpty()) {
            return false;
        }
        String name = call.getNameAsString();
        return name.startsWith("get") || name.startsWith("is") || name.equals("toString")
                || LogValueType.of(call.getScope().orElseThrow(), 0).declaration() instanceof RecordDeclaration;
    }

    public static boolean safeSetter(MethodCallExpr call) {
        if (call.getArguments().size() != 1 || !call.getNameAsString().startsWith("set")
                || DiagnosticMethods.target(call).filter(DirectProperties::trivialAccessor).isEmpty()) {
            return false;
        }
        Expression input = call.getArgument(0);
        if (input instanceof NameExpr name && LineBreakGuards.singleLine(name)) {
            return true;
        }
        return ConstantValues.evaluate(input).filter(String.class::isInstance)
                .map(String.class::cast).filter(text -> LineBreakPattern.present(text) == 0).isPresent();
    }
}
