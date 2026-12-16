package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.Statement;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;

@Component
public class DiscardedArrayCopyRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.DISCARDED_ARRAY_COPY_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет сохранение массива из параметра при наличии подготовленной, но неиспользуемой копии";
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
        for (Parameter input : file.nodesOf(Parameter.class)) {
            if (!input.getType().isArrayType() || input.isVarArgs()) {
                continue;
            }
            Node parent = input.getParentNode().orElse(null);
            if (parent instanceof ConstructorDeclaration constructor) {
                inspect(file, constructor.getBody(), input, violations);
            } else if (parent instanceof MethodDeclaration method && method.getBody().isPresent()) {
                inspect(file, method.getBody().get(), input, violations);
            }
        }
        return violations;
    }

    // Сохранение массива по ссылке допустимо. Нужна отдельная копия, не прочитанная ни разу.
    public void inspect(SourceFile file, BlockStmt body, Parameter input, List<Violation> violations) {
        List<VariableDeclarator> copies = new ArrayList<>();
        List<VariableDeclarator> buffers = new ArrayList<>();
        for (Statement statement : body.getStatements()) {
            if (!(statement instanceof ExpressionStmt step)) {
                continue;
            }
            Expression expression = step.getExpression();
            if (expression instanceof VariableDeclarationExpr locals) {
                for (VariableDeclarator local : locals.getVariables()) {
                    if (local.getInitializer().isEmpty()) {
                        continue;
                    }
                    Expression init = Nodes.unwrap(local.getInitializer().get());
                    if (init.isArrayCreationExpr() && local.getType().equals(input.getType())) {
                        buffers.add(local);
                    } else if (init instanceof MethodCallExpr call && returnsCopy(call, input)) {
                        copies.add(local);
                    }
                }
            } else if (expression instanceof MethodCallExpr call && arrayCopy(call)
                    && named(call.getArgument(0), input.getNameAsString())) {
                buffers.stream().filter(local -> named(call.getArgument(2), local.getNameAsString()))
                        .forEach(copies::add);
            } else if (!copies.isEmpty() && expression instanceof AssignExpr assignment && storesInput(assignment, input)) {
                for (VariableDeclarator copy : copies) {
                    if (unread(body, copy)) {
                        violations.add(violation(file, assignment, "В поле сохраняется исходный массив '"
                                + input.getNameAsString() + "', хотя подготовлена копия '" + copy.getNameAsString()
                                + "'. Копия нигде не читается. Проверьте источник присваивания")
                                .withConfidence(Confidence.PROBABLE));
                        break;
                    }
                }
            }
        }
    }

    public boolean storesInput(AssignExpr assignment, Parameter input) {
        if (assignment.getOperator() != AssignExpr.Operator.ASSIGN
                || !named(assignment.getValue(), input.getNameAsString())) {
            return false;
        }
        return LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) instanceof VariableDeclarator field
                && field.getParentNode().orElse(null) instanceof FieldDeclaration
                && field.getType().equals(input.getType());
    }

    public boolean returnsCopy(MethodCallExpr call, Parameter input) {
        if (call.getNameAsString().equals("clone") && call.getArguments().isEmpty()) {
            return call.getScope().filter(scope -> named(scope, input.getNameAsString())).isPresent();
        }
        int size = call.getArguments().size();
        return (call.getNameAsString().equals("copyOf") && size == 2
                || call.getNameAsString().equals("copyOfRange") && size == 3)
                && named(call.getArgument(0), input.getNameAsString())
                && MethodCalls.isStaticCallOn(call, "java.util.Arrays");
    }

    public boolean named(Expression expression, String name) {
        return Nodes.unwrap(expression) instanceof NameExpr variable && variable.getNameAsString().equals(name);
    }

    public boolean arrayCopy(MethodCallExpr call) {
        return call.getNameAsString().equals("arraycopy") && call.getArguments().size() == 5
                && MethodCalls.isStaticCallOn(call, "java.lang.System");
    }

    public boolean unread(BlockStmt body, VariableDeclarator copy) {
        return body.findFirst(NameExpr.class, reference -> reference.getNameAsString().equals(copy.getNameAsString())
                && !writeOnly(reference)).isEmpty();
    }

    public boolean writeOnly(NameExpr reference) {
        Node parent = reference.getParentNode().orElse(null);
        if (parent instanceof ArrayAccessExpr element && element.getName() == reference) {
            return element.getParentNode().orElse(null) instanceof AssignExpr write
                    && write.getTarget() == element && write.getOperator() == AssignExpr.Operator.ASSIGN;
        }
        return parent instanceof MethodCallExpr call && arrayCopy(call) && call.getArgument(2) == reference;
    }
}
