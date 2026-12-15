package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.stmt.SynchronizedStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;

@Component
public class InstanceWritesStaticFieldRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.INSTANCE_WRITES_STATIC_FIELD_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет запись параметра экземпляра в общее статическое поле";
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
        for (AssignExpr write : sourceFile.nodesOf(AssignExpr.class)) {
            if (write.getOperator() != AssignExpr.Operator.ASSIGN
                    || !Nodes.unwrap(write.getValue()).isNameExpr()
                    || !(LocalTypes.findDeclaration(write.getValue()).orElse(null) instanceof Parameter parameter)
                    || !(parameter.getParentNode().orElse(null) instanceof MethodDeclaration method)
                    || !instanceSetter(method) || !directWrite(write, method)
                    || !(method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)) {
                continue;
            }
            VariableDeclarator variable = targetField(Nodes.unwrap(write.getTarget()), owner);
            if (variable != null && variable.getParentNode().orElse(null) instanceof FieldDeclaration field
                    && field.isStatic() && !field.isFinal() && field.getParentNode().orElse(null) == owner) {
                violations.add(violation(sourceFile, write, "Метод экземпляра '" + method.getNameAsString()
                        + "' изменяет статическое поле '" + variable.getNameAsString()
                        + "' сразу для всех экземпляров. Проверьте, должно ли поле быть общим"));
            }
        }
        return violations;
    }

    public boolean instanceSetter(MethodDeclaration method) {
        String name = method.getNameAsString();
        return !method.isStatic() && method.getParameters().size() == 1
                && name.startsWith("set") && name.length() > 3 && Character.isUpperCase(name.charAt(3));
    }

    public VariableDeclarator targetField(Expression target, ClassOrInterfaceDeclaration owner) {
        if (target.isFieldAccessExpr()) {
            Expression scope = target.asFieldAccessExpr().getScope();
            if (scope.isNameExpr() && scope.asNameExpr().getNameAsString().equals(owner.getNameAsString())
                    && LocalTypes.findDeclaration(scope).isEmpty()) {
                return LocalTypes.findField(target, target.asFieldAccessExpr().getNameAsString()).orElse(null);
            }
            if (!scope.isThisExpr() || scope.asThisExpr().getTypeName().isPresent()) {
                return null;
            }
        }
        return LocalTypes.findDeclaration(target).filter(VariableDeclarator.class::isInstance)
                .map(VariableDeclarator.class::cast).orElse(null);
    }

    public boolean directWrite(AssignExpr write, MethodDeclaration method) {
        for (Node node = write; node != method; node = node.getParentNode().orElse(null)) {
            if (node == null || node instanceof LambdaExpr || node instanceof MethodDeclaration || node instanceof ClassOrInterfaceDeclaration
                    || node instanceof SynchronizedStmt lock && !Nodes.unwrap(lock.getExpression()).isThisExpr()) {
                return false;
            }
        }
        return true;
    }
}
