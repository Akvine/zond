package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.StableIntegerExpressions;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Component
public class IdenticalOperandsRule extends AbstractRule {
    private static final Set<String> STRING_COMPARISONS = Set.of("contains", "startsWith", "endsWith",
            "equalsIgnoreCase", "compareToIgnoreCase");
    private static final Set<BinaryExpr.Operator> NAN_CHECKS = Set.of(BinaryExpr.Operator.EQUALS,
            BinaryExpr.Operator.NOT_EQUALS, BinaryExpr.Operator.LESS_EQUALS, BinaryExpr.Operator.GREATER_EQUALS);
    private static final Set<String> COLLECTION_OPERATIONS = Set.of("removeAll", "retainAll", "addAll");
    private static final Set<String> COLLECTION_TYPES = Set.of(
            "Collection", "List", "Set", "ArrayList", "LinkedList", "HashSet", "TreeSet", "LinkedHashSet");

    // Для + и * одинаковые операнды - обычное дело (a + a, a * a), поэтому их здесь нет
    private static final Set<BinaryExpr.Operator> OPERATORS = Set.of(
            BinaryExpr.Operator.EQUALS, BinaryExpr.Operator.NOT_EQUALS,
            BinaryExpr.Operator.AND, BinaryExpr.Operator.OR,
            BinaryExpr.Operator.BINARY_AND, BinaryExpr.Operator.BINARY_OR, BinaryExpr.Operator.XOR,
            BinaryExpr.Operator.MINUS, BinaryExpr.Operator.DIVIDE, BinaryExpr.Operator.REMAINDER,
            BinaryExpr.Operator.LESS, BinaryExpr.Operator.GREATER,
            BinaryExpr.Operator.LESS_EQUALS, BinaryExpr.Operator.GREATER_EQUALS);

    @Override
    public String code() {
        return RuleCodes.IDENTICAL_OPERANDS_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторяющиеся операнды, сравнение и присваивание значения самому себе";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (BinaryExpr binary : sourceFile.nodesOf(BinaryExpr.class)) {
            Expression left = Nodes.unwrap(binary.getLeft());
            if (!OPERATORS.contains(binary.getOperator()) || left.isLiteralExpr()
                    || !sameValue(left, Nodes.unwrap(binary.getRight())) && !StableIntegerExpressions.equivalent(binary)) {
                continue;
            }
            if (NAN_CHECKS.contains(binary.getOperator())
                    && (FloatingPointEqualityRule.isNaNConstant(left)
                    || LocalTypes.typeOf(left).filter(type -> type.equals("double") || type.equals("float")).isPresent())) {
                continue;
            }
            violations.add(violation(sourceFile, binary,
                    "Одинаковые операнды в '" + binary + "'. Проверьте второй операнд"));
        }
        for (AssignExpr assignment : sourceFile.nodesOf(AssignExpr.class)) {
            if (assignment.getOperator() != AssignExpr.Operator.ASSIGN) {
                continue;
            }
            Expression target = Nodes.unwrap(assignment.getTarget());
            Expression value = Nodes.unwrap(assignment.getValue());
            if (value instanceof UnaryExpr update && isUpdate(update) && sameValue(target, Nodes.unwrap(update.getExpression()))
                    && LocalTypes.findDeclaration(target).isPresent()) {
                String reason = update.getOperator().isPostfix()
                        ? "записывается старое значение, изменение теряется"
                        : "изменённое значение записывается дважды";
                violations.add(violation(sourceFile, assignment, "В выражении '" + assignment + "' " + reason));
            } else if (isSelfAssignment(assignment, target, value)) {
                violations.add(violation(sourceFile, assignment, "Самоприсваивание '" + assignment
                        + "'. Проверьте, не перепутаны ли имя параметра и поле объекта"));
            }
        }
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (isSelfComparison(call)) {
                violations.add(violation(sourceFile, call,
                        "В '" + call + "' значение сравнивается с самим собой. Проверьте аргумент"));
            } else if (isSelfModification(call)) {
                violations.add(violation(sourceFile, call, "Коллекция передана самой себе в '" + call
                        + "'. Проверьте аргумент групповой операции"));
            }
        }
        return violations;
    }

    public boolean isSelfAssignment(AssignExpr assignment, Expression target, Expression value) {
        if (target.isArrayAccessExpr()) {
            return sameValue(target, value) && target.findAll(NameExpr.class).stream().noneMatch(this::volatileRead)
                    && target.findAll(FieldAccessExpr.class).stream()
                    .noneMatch(this::volatileRead);
        }
        if (target.isFieldAccessExpr() && target.asFieldAccessExpr().getScope().isNameExpr()
                && value.isNameExpr() && target.asFieldAccessExpr().getNameAsString().equals(value.toString())) {
            Expression qualifier = target.asFieldAccessExpr().getScope();
            Node declared = LocalTypes.findDeclaration(value).orElse(null);
            return declared instanceof VariableDeclarator variable
                    && variable.getParentNode().orElse(null) instanceof FieldDeclaration field
                    && field.isStatic() && !field.isVolatile() && LocalTypes.findDeclaration(qualifier).isEmpty()
                    && field.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner
                    && owner.getNameAsString().equals(qualifier.toString());
        }
        if (LocalTypes.findDeclaration(target).isEmpty()) {
            return false;
        }
        if (sameValue(target, value)) {
            return true;
        }
        // Обратная запись в поле через временную переменную. Копии между разными локальными
        // переменными относятся к анализу неиспользованных значений.
        if (LocalTypes.findDeclaration(target).flatMap(Node::getParentNode)
                .filter(FieldDeclaration.class::isInstance).isEmpty()
                || !value.isNameExpr() || !(LocalTypes.findDeclaration(value).orElse(null) instanceof VariableDeclarator copy)
                || !(assignment.getParentNode().orElse(null) instanceof ExpressionStmt current)
                || !(current.getParentNode().orElse(null) instanceof BlockStmt block)
                || !(copy.getParentNode().orElse(null) instanceof VariableDeclarationExpr decl)
                || decl.getVariables().size() != 1 || copy.getInitializer().isEmpty()
                || !LocalTypes.typeOf(target).equals(LocalTypes.typeOf(value))) {
            return false;
        }
        int index = block.getStatements().indexOf(current);
        return index > 0 && decl.getParentNode().orElse(null) == block.getStatement(index - 1)
                && sameValue(target, Nodes.unwrap(copy.getInitializer().get()));
    }

    public boolean volatileRead(Expression expression) {
        return LocalTypes.findDeclaration(expression).flatMap(Node::getParentNode)
                .filter(FieldDeclaration.class::isInstance).map(FieldDeclaration.class::cast)
                .filter(FieldDeclaration::isVolatile).isPresent();
    }

    public boolean isUpdate(UnaryExpr unary) {
        return switch (unary.getOperator()) {
            case PREFIX_INCREMENT, PREFIX_DECREMENT, POSTFIX_INCREMENT, POSTFIX_DECREMENT -> true;
            default -> false;
        };
    }

    public boolean isSelfModification(MethodCallExpr call) {
        if (!COLLECTION_OPERATIONS.contains(call.getNameAsString()) || call.getArguments().size() != 1
                || call.getScope().isEmpty()) {
            return false;
        }
        Expression collection = Nodes.unwrap(call.getScope().get());
        return sameValue(collection, Nodes.unwrap(call.getArgument(0)))
                && LocalTypes.isAnyOf(collection, COLLECTION_TYPES, () -> false);
    }

    public boolean isSelfComparison(MethodCallExpr call) {
        if (MethodCalls.isObjectsEquality(call)) {
            return sameValue(Nodes.unwrap(call.getArgument(0)), Nodes.unwrap(call.getArgument(1)));
        }
        if (call.getArguments().size() != 1) {
            return false;
        }
        String method = call.getNameAsString();
        if (STRING_COMPARISONS.contains(method) && call.getScope().isPresent()) {
            Expression receiver = Nodes.unwrap(call.getScope().get());
            return sameValue(receiver, Nodes.unwrap(call.getArgument(0)))
                    && (LibraryTypes.matches(receiver, Set.of("String"))
                    || method.equals("contains") && LibraryTypes.matches(receiver, COLLECTION_TYPES));
        }
        if (!(method.equals("equals") || method.equals("compareTo"))) {
            return false;
        }
        Expression argument = Nodes.unwrap(call.getArgument(0));
        if (call.getScope().isEmpty()) {
            return argument.isThisExpr() && argument.asThisExpr().getTypeName().isEmpty();
        }
        return sameValue(Nodes.unwrap(call.getScope().get()), argument);
    }

    public boolean sameValue(Expression left, Expression right) {
        // this.field и field совпадают только если параметр или локальная переменная не затеняют поле.
        if (!left.equals(right)) {
            if (!(left.isNameExpr() && right.isFieldAccessExpr() || right.isNameExpr() && left.isFieldAccessExpr())) {
                return false;
            }
            if (left.isFieldAccessExpr() && !isThisField(left) || right.isFieldAccessExpr() && !isThisField(right)) {
                return false;
            }
            if (LocalTypes.findDeclaration(left).filter(node -> LocalTypes.findDeclaration(right).orElse(null) == node)
                    .isEmpty()) {
                return false;
            }
        }
        return !hasSideEffects(left) && !left.isArrayCreationExpr() && !left.isLambdaExpr()
                && !left.isMethodReferenceExpr() && !volatileRead(left);
    }

    public boolean isThisField(Expression expression) {
        Expression scope = expression.asFieldAccessExpr().getScope();
        return scope.isThisExpr() && scope.asThisExpr().getTypeName().isEmpty();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    // next() == next(), i++ < i++: одинаковый текст, но разные значения
    private boolean hasSideEffects(Expression expression) {
        return !expression.findAll(MethodCallExpr.class).isEmpty()
                || !expression.findAll(ObjectCreationExpr.class).isEmpty()
                || !expression.findAll(AssignExpr.class).isEmpty()
                || expression.findAll(UnaryExpr.class).stream()
                .anyMatch(this::isUpdate);
    }
}
