package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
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
public class ConstructorFieldReadRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.CONSTRUCTOR_FIELD_READ_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет проверку неинициализированного поля вместо аргумента конструктора";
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
        for (ConstructorDeclaration constructor : sourceFile.nodesOf(ConstructorDeclaration.class)) {
            if (!(constructor.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                    || owner.getMembers().stream().anyMatch(member -> member.isInitializerDeclaration()
                    && !member.asInitializerDeclaration().isStatic())) {
                continue;
            }
            List<Statement> statements = constructor.getBody().getStatements();
            for (int i = 0; i + 1 < statements.size(); i++) {
                if (!(statements.get(i) instanceof IfStmt guard) || !validation(guard)) {
                    break;
                }
                Statement next = statements.get(i + 1);
                if (next.isExpressionStmt() && next.asExpressionStmt().getExpression() instanceof AssignExpr assignment
                        && assignment.getOperator() == AssignExpr.Operator.ASSIGN) {
                    inspect(sourceFile, guard, assignment, owner, constructor, violations);
                }
            }
        }
        return violations;
    }

    // До проверки допустим только префикс из проверок с выходом через throw.
    // Делегирующий конструктор, вызов инициализатора или иная запись разрывают доказательство.
    public boolean validation(IfStmt guard) {
        Statement failure = guard.getThenStmt();
        if (failure.isBlockStmt() && failure.asBlockStmt().getStatements().size() == 1) {
            failure = failure.asBlockStmt().getStatement(0);
        }
        return failure.isThrowStmt() && guard.getElseStmt().isEmpty()
                && guard.getCondition().findFirst(AssignExpr.class).isEmpty()
                && guard.getCondition().findFirst(MethodCallExpr.class).isEmpty()
                && guard.getCondition().findFirst(UnaryExpr.class, unary -> switch (unary.getOperator()) {
                    case POSTFIX_INCREMENT, POSTFIX_DECREMENT, PREFIX_INCREMENT, PREFIX_DECREMENT -> true;
                    default -> false;
                }).isEmpty();
    }

    public void inspect(SourceFile file, IfStmt guard, AssignExpr assignment, ClassOrInterfaceDeclaration owner,
                        ConstructorDeclaration constructor, List<Violation> violations) {
        if (!(LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) instanceof VariableDeclarator variable)
                || variable.getInitializer().isPresent()
                || !(variable.getParentNode().orElse(null) instanceof FieldDeclaration declaration)
                || declaration.isStatic() || declaration.isVolatile() || declaration.getParentNode().orElse(null) != owner
                || !(Nodes.unwrap(guard.getCondition()) instanceof BinaryExpr relation)
                || !reads(relation, variable) || mayBeInitialized(owner)) {
            return;
        }
        boolean fromParameter = assignment.getValue().findFirst(NameExpr.class,
                name -> LocalTypes.findDeclaration(name).orElse(null) instanceof Parameter parameter
                        && parameter.getParentNode().orElse(null) == constructor).isPresent();
        if (fromParameter) {
            violations.add(violation(file, relation, "Проверка поля '" + variable.getNameAsString()
                    + "' выполняется до его инициализации в конструкторе. Проверьте аргумент конструктора"));
        }
    }

    public boolean reads(BinaryExpr relation, VariableDeclarator variable) {
        return switch (relation.getOperator()) {
            case EQUALS, NOT_EQUALS, LESS, LESS_EQUALS, GREATER, GREATER_EQUALS ->
                    LocalTypes.findDeclaration(relation.getLeft()).orElse(null) == variable
                            || LocalTypes.findDeclaration(relation.getRight()).orElse(null) == variable;
            default -> false;
        };
    }

    public boolean mayBeInitialized(ClassOrInterfaceDeclaration owner) {
        return !owner.getExtendedTypes().isEmpty() || owner.getFields().stream()
                .filter(field -> !field.isStatic())
                .flatMap(field -> field.getVariables().stream())
                .flatMap(variable -> variable.getInitializer().stream())
                .anyMatch(value -> value.findFirst(MethodCallExpr.class).isPresent()
                        || value.findFirst(AssignExpr.class).isPresent()
                        || value.findFirst(ThisExpr.class).isPresent());
    }
}
