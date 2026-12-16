package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

import java.util.ArrayList;
import java.util.List;

@Component
public class UnconditionalRecursionRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.UNCONDITIONAL_RECURSION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет безусловный вызов той же перегрузки метода без возможности завершения";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodDeclaration method : sourceFile.nodesOf(MethodDeclaration.class)) {
            if (method.getBody().isEmpty() || method.getBody().get().getStatements().isEmpty()
                    || !(method.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)) {
                continue;
            }
            Statement first = method.getBody().get().getStatement(0);
            if (immediateCall(first) instanceof MethodCallExpr call && MethodCalls.matches(method, call)
                    && sameReceiver(call, owner, method) && sameOverload(method, call)) {
                violations.add(violation(sourceFile, call, "Метод '" + method.getSignature()
                        + "' безусловно вызывает сам себя. Проверьте имя метода, перегрузку и условие выхода"));
            }
        }
        return violations;
    }

    // Не заходим внутрь условных выражений и лямбд. Даже совпадающий вызов
    // в правом операнде && или || может никогда не выполниться.
    public Expression immediateCall(Statement first) {
        Expression value;
        if (first instanceof ReturnStmt result) {
            value = result.getExpression().map(Nodes::unwrap).orElse(null);
        } else if (first.isExpressionStmt()) {
            value = Nodes.unwrap(first.asExpressionStmt().getExpression());
        } else {
            return null;
        }
        if (value != null && value.isCastExpr()) {
            return Nodes.unwrap(value.asCastExpr().getExpression());
        }
        return value;
    }

    public boolean sameReceiver(MethodCallExpr call, TypeDeclaration<?> owner, MethodDeclaration method) {
        if (call.getScope().isEmpty()) {
            return true;
        }
        Expression scope = Nodes.unwrap(call.getScope().get());
        if (scope.isThisExpr()) {
            return scope.asThisExpr().getTypeName().isEmpty();
        }
        return method.isStatic() && scope.isNameExpr()
                && scope.asNameExpr().getNameAsString().equals(owner.getNameAsString())
                && LocalTypes.findDeclaration(scope).isEmpty();
    }

    public boolean sameOverload(MethodDeclaration method, MethodCallExpr call) {
        // Сам тип лямбды зависит от выбора перегрузки. При неполном classpath
        // решатель может выбрать Runnable вместо Supplier<T> даже при return value.
        if (call.getArguments().stream().map(Nodes::unwrap)
                .anyMatch(argument -> argument.isLambdaExpr() || argument.isMethodReferenceExpr())) {
            return false;
        }
        if (MethodCalls.findCallee(call, List.of(method)).isEmpty()) {
            return false;
        }
        if (Types.declaration(call).isPresent()) {
            return true;
        }
        // Без решателя у родителя может быть более точная перегрузка.
        // В этом случае доверяем только аргументам с теми же типами.
        if (call.getArguments().size() != method.getParameters().size()) {
            return false;
        }
        for (int i = 0; i < call.getArguments().size(); i++) {
            String type = LocalTypes.typeName(method.getParameter(i).getType());
            if (method.getParameter(i).isVarArgs()
                    || LocalTypes.typeOf(call.getArgument(i)).filter(type::equals).isEmpty()) {
                return false;
            }
        }
        return true;
    }
}
