package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.InstanceOfExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.resolution.types.ResolvedType;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

import java.util.ArrayList;
import java.util.List;

@Component
public class WrongEqualsCastRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.WRONG_EQUALS_CAST_RULE_CODE;
    }

    @Override
    public String description() {
        return "Проверяет приведение аргумента equals после сравнения фактических классов объектов";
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
        for (CastExpr cast : sourceFile.nodesOf(CastExpr.class)) {
            MethodDeclaration method = Nodes.enclosingCallable(cast)
                    .filter(MethodDeclaration.class::isInstance).map(MethodDeclaration.class::cast).orElse(null);
            if (method == null || !method.getNameAsString().equals("equals") || method.isStatic()
                    || method.getParameters().size() != 1 || !method.getType().asString().equals("boolean")
                    || !(method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                    || owner.isAbstract() || owner.isInterface()) {
                continue;
            }
            Parameter other = method.getParameter(0);
            if (!argument(cast.getExpression(), other) || ConstantValues.isReassigned(other)
                    || !LibraryTypes.isType(other.getType(), "java.lang.Object")
                    || !Guards.isProven(cast, (check, truth) -> sameClass(check, truth, other), call -> false)
                    || method.findFirst(InstanceOfExpr.class, check -> argument(check.getExpression(), other)).isPresent()
                    || !incompatible(owner, cast)) {
                continue;
            }
            violations.add(violation(sourceFile, cast, "В equals проверено совпадение классов объектов. Для "
                    + owner.getNameAsString() + " приведение аргумента к " + cast.getType().asString()
                    + " может завершиться ClassCastException. Проверьте тип сравниваемого объекта"));
        }
        return violations;
    }

    public boolean sameClass(Expression expression, boolean truth, Parameter other) {
        if (!(expression instanceof BinaryExpr test)
                || test.getOperator() != (truth ? BinaryExpr.Operator.EQUALS : BinaryExpr.Operator.NOT_EQUALS)) {
            return false;
        }
        return classOf(test.getLeft(), null) && classOf(test.getRight(), other)
                || classOf(test.getRight(), null) && classOf(test.getLeft(), other);
    }

    public boolean classOf(Expression expression, Parameter parameter) {
        if (!(Nodes.unwrap(expression) instanceof MethodCallExpr call)
                || !call.getNameAsString().equals("getClass") || !call.getArguments().isEmpty()) {
            return false;
        }
        if (parameter == null) {
            return call.getScope().isEmpty() || call.getScope().map(Nodes::unwrap)
                    .filter(scope -> scope.isThisExpr() && scope.asThisExpr().getTypeName().isEmpty()).isPresent();
        }
        return call.getScope().filter(scope -> argument(scope, parameter)).isPresent();
    }

    public boolean argument(Expression expression, Parameter other) {
        Expression value = Nodes.unwrap(expression);
        return value.isNameExpr() && LocalTypes.findDeclaration(value).orElse(null) == other;
    }

    public boolean incompatible(ClassOrInterfaceDeclaration owner, CastExpr cast) {
        synchronized (Types.class) {
            try {
                ResolvedType target = Types.resolve(cast.getType()).orElse(null);
                if (target == null || !target.isReferenceType()) {
                    return false;
                }
                String name = target.asReferenceType().getQualifiedName();
                return !name.equals("java.lang.Object") && !owner.resolve().getQualifiedName().equals(name)
                        && owner.resolve().getAllAncestors().stream().map(ResolvedReferenceType::getQualifiedName)
                        .noneMatch(name::equals);
            } catch (RuntimeException | StackOverflowError ignored) {
                return false;
            }
        }
    }
}
