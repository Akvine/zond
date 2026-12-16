package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

@Component
public class UnguardedLazyFieldRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.UNGUARDED_LAZY_FIELD_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет разыменование лениво создаваемого поля в начале публичного метода";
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
    public List<Violation> check(SourceFile file) {
        List<Violation> violations = new ArrayList<>();
        Set<VariableDeclarator> lazyFields = Collections.newSetFromMap(new IdentityHashMap<>());
        for (IfStmt guard : file.nodesOf(IfStmt.class)) {
            VariableDeclarator field = lazyField(guard);
            if (field != null && accessibleBeforeInitialization(field)) {
                lazyFields.add(field);
            }
        }
        if (lazyFields.isEmpty()) {
            return violations;
        }
        for (MethodCallExpr call : file.nodesOf(MethodCallExpr.class)) {
            Expression receiver = call.getScope().map(Nodes::unwrap).orElse(null);
            if (receiver == null || !receiver.isNameExpr() && !receiver.isFieldAccessExpr()
                    || !(call.getParentNode().orElse(null) instanceof ExpressionStmt statement)) {
                continue;
            }
            if (LocalTypes.findDeclaration(receiver).orElse(null) instanceof VariableDeclarator field
                    && lazyFields.contains(field) && firstAction(statement, field)
                    && Types.bytecodeMethod(call).filter(ResolvedMethodDeclaration::isStatic).isEmpty()) {
                violations.add(violation(file, call, "Поле '" + field.getNameAsString()
                        + "' создаётся по требованию. При первом обращении после создания объекта оно может "
                        + "быть null. Проверьте инициализацию перед вызовом " + call.getNameAsString())
                        .withConfidence(Confidence.PROBABLE));
            }
        }
        return violations;
    }

    public VariableDeclarator lazyField(IfStmt guard) {
        if (!(Nodes.unwrap(guard.getCondition()) instanceof BinaryExpr test)
                || test.getOperator() != BinaryExpr.Operator.EQUALS || guard.getElseStmt().isPresent()) {
            return null;
        }
        Expression variable;
        if (Nodes.unwrap(test.getLeft()).isNullLiteralExpr()) {
            variable = test.getRight();
        } else if (Nodes.unwrap(test.getRight()).isNullLiteralExpr()) {
            variable = test.getLeft();
        } else {
            return null;
        }
        Statement first = guard.getThenStmt();
        if (first instanceof BlockStmt block && !block.getStatements().isEmpty()) {
            first = block.getStatement(0);
        }
        if (!(first instanceof ExpressionStmt step) || !(step.getExpression() instanceof AssignExpr assignment)
                || assignment.getOperator() != AssignExpr.Operator.ASSIGN
                || !Nodes.unwrap(assignment.getValue()).isObjectCreationExpr()) {
            return null;
        }
        Node declared = LocalTypes.findDeclaration(variable).orElse(null);
        if (declared instanceof VariableDeclarator field && field.getParentNode().orElse(null) instanceof FieldDeclaration
                && LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) == field) {
            return field;
        }
        return null;
    }

    // Достаточно одного пути создания объекта без записи. Скрытый вызов инициализатора не считаем пустым.
    public boolean accessibleBeforeInitialization(VariableDeclarator field) {
        if (!(field.getParentNode().orElse(null) instanceof FieldDeclaration declaration)
                || declaration.isStatic() || declaration.isFinal() || !declaration.getAnnotations().isEmpty()
                || field.getInitializer().filter(value -> !value.isNullLiteralExpr()).isPresent()
                || !(declaration.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                || owner.isAbstract() || owner.isInterface() || !owner.getExtendedTypes().isEmpty()) {
            return false;
        }
        if (owner.getMembers().stream().anyMatch(member -> member.isInitializerDeclaration()
                && !member.asInitializerDeclaration().isStatic())
                || owner.isAnnotationPresent("AllArgsConstructor") || owner.isAnnotationPresent("Builder")
                || owner.getMethods().stream().anyMatch(method -> method.getAnnotations().stream()
                        .anyMatch(annotation -> annotation.getName().getIdentifier().equals("PostConstruct")))
                || owner.getFields().stream().anyMatch(this::callsInitializer)) {
            return false;
        }
        return owner.getConstructors().isEmpty() || owner.getConstructors().stream()
                .anyMatch(constructor -> !constructor.isPrivate() && constructor.getBody().getStatements().isEmpty());
    }

    public boolean callsInitializer(FieldDeclaration field) {
        return !field.isStatic() && field.findFirst(MethodCallExpr.class, call -> call.getScope().isEmpty()
                || call.getScope().get().isThisExpr()).isPresent();
    }

    // От вызова до входа в метод проходим только первые операторы и простые ветки по аргументам.
    public boolean firstAction(Statement statement, VariableDeclarator field) {
        Node node = statement;
        while (true) {
            Node parent = node.getParentNode().orElse(null);
            if (parent instanceof BlockStmt block && block.getStatement(0) == node) {
                node = block;
            } else if (parent instanceof IfStmt branch && parameterCondition(branch.getCondition())) {
                node = branch;
            } else {
                return parent instanceof MethodDeclaration method && method.isPublic() && !method.isStatic()
                        && method.getParentNode().orElse(null) == field.getParentNode()
                        .flatMap(Node::getParentNode).orElse(null);
            }
        }
    }

    public boolean parameterCondition(Expression condition) {
        Expression value = Nodes.unwrap(condition);
        if (value instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            value = Nodes.unwrap(unary.getExpression());
        }
        if (value instanceof MethodCallExpr call && call.getScope().isPresent()
                && call.getArguments().stream().allMatch(Expression::isLiteralExpr)) {
            return LocalTypes.findDeclaration(call.getScope().get()).orElse(null) instanceof Parameter input
                    && LocalTypes.typeName(input.getType()).equals("String");
        }
        return LocalTypes.findDeclaration(value).orElse(null) instanceof Parameter input
                && input.getType().isPrimitiveType();
    }
}
