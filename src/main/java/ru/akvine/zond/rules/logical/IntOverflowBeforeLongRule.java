package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.IntWidening;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

@Component
public class IntOverflowBeforeLongRule extends AbstractRule {
    private static final Set<String> WIDE_TYPES = Set.of("long", "Long", "double", "float");

    @Override
    public String code() {
        return RuleCodes.INT_OVERFLOW_BEFORE_LONG_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет переполнение целочисленного выражения до расширения в long, double или float";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        Set<BinaryExpr> reported = Collections.newSetFromMap(new IdentityHashMap<>());
        for (BinaryExpr expression : sourceFile.nodesOf(BinaryExpr.class)) {
            if (!IntWidening.ARITHMETIC.contains(expression.getOperator())) {
                continue;
            }
            String target = targetType(expression);
            if (!WIDE_TYPES.contains(target)) {
                continue;
            }
            boolean real = target.equals("float") || target.equals("double");
            IntWidening widening = new IntWidening(real);
            widening.evaluate(expression);
            BinaryExpr risk = widening.overflow();
            if (risk != null && reported.add(risk)) {
                violations.add(violation(sourceFile, risk, "Выражение '" + risk + "' вычисляется в int"
                        + " и может переполниться ещё до расширения в " + target
                        + ". Расширьте тип операнда до вычисления и при необходимости измените"
                        + " тип промежуточной переменной"));
            }
        }
        violations.sort(Comparator.comparingInt(Violation::line));
        return violations;
    }

    public String targetType(BinaryExpr expression) {
        Expression root = expression;
        while (root.getParentNode().orElse(null) instanceof EnclosedExpr parentheses) {
            root = parentheses;
        }
        Node parent = root.getParentNode().orElse(null);
        if (parent instanceof VariableDeclarator variable) {
            return LocalTypes.typeName(variable.getType());
        }
        if (parent instanceof CastExpr cast) {
            return LocalTypes.typeName(cast.getType());
        }
        if (parent instanceof ReturnStmt result
                && Nodes.enclosingCallable(result).orElse(null) instanceof MethodDeclaration method
                && !Nodes.isInNestedScope(result, method)) {
            return LocalTypes.typeName(method.getType());
        }
        if (parent instanceof AssignExpr assignment && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                && assignment.getValue() == root) {
            return LocalTypes.typeOf(assignment.getTarget()).orElse("");
        }
        // Сложение в аргументах очень часто обозначает конкатенацию строк.
        // Решатель перегрузок запускаем только для реально интересующих произведений.
        if (parent instanceof MethodCallExpr call && expression.getOperator() == BinaryExpr.Operator.MULTIPLY) {
            for (int i = 0; i < call.getArguments().size(); i++) {
                if (call.getArgument(i) == root) {
                    return parameterType(call, i);
                }
            }
        }
        return "";
    }

    public String parameterType(MethodCallExpr call, int index) {
        synchronized (Types.class) {
            ResolvedMethodDeclaration resolved = Types.bytecodeMethod(call).orElse(null);
            if (resolved != null) {
                try {
                    if (index < resolved.getNumberOfParams() && !resolved.getParam(index).isVariadic()) {
                        return resolved.getParam(index).getType().describe();
                    }
                } catch (RuntimeException | StackOverflowError ignored) {
                    // Неразрешённые зависимости. Попробуем объявление из исходников.
                }
            }
        }
        MethodDeclaration method = Types.declaration(call).orElse(null);
        if (method == null && call.getScope().filter(scope -> !scope.isThisExpr()).isEmpty()) {
            TypeDeclaration<?> owner = call.findAncestor(TypeDeclaration.class).orElse(null);
            if (owner != null) {
                method = MethodCalls.findCallee(call, owner.getMethodsByName(call.getNameAsString())).orElse(null);
            }
        }
        if (method == null || index >= method.getParameters().size() || method.getParameter(index).isVarArgs()) {
            return "";
        }
        return LocalTypes.typeName(method.getParameter(index).getType());
    }
}
