package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ArrayTextArguments;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

@Component
public class ArrayMethodsRule extends AbstractRule {
    private static final String ARRAY_SUFFIX = "[]";

    // Метод Object, вызванный на массиве, и то, чем его надо заменить
    private static final Map<String, String> REPLACEMENTS = Map.of(
            "equals", "Arrays.equals(a, b)",
            "hashCode", "Arrays.hashCode(a)",
            "toString", "Arrays.toString(a)");

    @Override
    public String code() {
        return RuleCodes.ARRAY_METHODS_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет сравнение, хеширование и вывод массивов через методы Object";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            String method = call.getNameAsString();
            shallowOperation(call).ifPresent(message -> violations.add(violation(sourceFile, call, message)));
            for (Expression argument : ArrayTextArguments.arraysRenderedAsObjects(call)) {
                violations.add(violation(sourceFile, argument, suggestion("toString", argument)));
            }
            if (method.equals("equals") && call.getArguments().size() == 1 && !isArray(call.getArgument(0))) {
                continue;
            }
            if (REPLACEMENTS.containsKey(method) && call.getScope().filter(this::isArray).isPresent()) {
                violations.add(violation(sourceFile, call, suggestion(method, call.getScope().get())));
            } else if (MethodCalls.isObjectsEquality(call) && isArray(call.getArgument(0)) && isArray(call.getArgument(1))) {
                violations.add(violation(sourceFile, call, suggestion("equals", call.getArgument(0))));
            } else if (call.getArguments().size() == 1) {
                String operation = method.equals("hashCode") ? method : "toString";
                convertedArray(call).ifPresent(array ->
                        violations.add(violation(sourceFile, call, suggestion(operation, array))));
            }
        }
        for (BinaryExpr sum : sourceFile.nodesOf(BinaryExpr.class)) {
            if (isArrayIdentityResult(sum)) {
                violations.add(violation(sourceFile, sum, "В '" + sum
                        + "' сравниваются ссылки на массивы. Для сравнения содержимого используйте "
                        + (arrayType(sum.getLeft()).endsWith("[][]") ? "Arrays.deepEquals" : "Arrays.equals"))
                        .withLevel(ErrorLevel.MINOR));
            }
            if (sum.getOperator() != BinaryExpr.Operator.PLUS) {
                continue;
            }
            if (isArray(sum.getRight()) && isString(sum.getLeft())) {
                violations.add(violation(sourceFile, sum.getRight(), suggestion("toString", sum.getRight())));
            } else if (isArray(sum.getLeft()) && isString(sum.getRight())) {
                violations.add(violation(sourceFile, sum.getLeft(), suggestion("toString", sum.getLeft())));
            }
        }
        for (AssignExpr assign : sourceFile.nodesOf(AssignExpr.class)) {
            if (assign.getOperator() == AssignExpr.Operator.PLUS && isArray(assign.getValue())
                    && isString(assign.getTarget())) {
                violations.add(violation(sourceFile, assign, suggestion("toString", assign.getValue())));
            }
        }
        return violations;
    }

    public Optional<String> shallowOperation(MethodCallExpr call) {
        String name = call.getNameAsString();
        int count = call.getArguments().size();
        if (name.equals("hash") && count > 0 && MethodCalls.isStaticCallOn(call, "java.util.Objects")) {
            for (Expression argument : call.getArguments()) {
                // Единственный Object[] раскрывается в varargs. Для вложенных массивов этого недостаточно.
                if (isArray(argument) && (count > 1 || !ArrayTextArguments.isReferenceArray(argument)
                        || arrayType(argument).endsWith("[][]"))) {
                    return Optional.of("Objects.hash учитывает идентичность массива '" + argument
                            + "'. Для хеша по содержимому вычислите хеш массива отдельно через "
                            + (arrayType(argument).endsWith("[][]") ? "Arrays.deepHashCode" : "Arrays.hashCode"));
                }
            }
        }
        if ((name.equals("equals") && count == 2 || name.equals("hashCode") && count == 1)
                && MethodCalls.isStaticCallOn(call, "java.util.Arrays")
                && call.getArguments().stream().allMatch(value -> arrayType(value).endsWith("[][]"))) {
            String alternative = name.equals("equals") ? "Arrays.deepEquals" : "Arrays.deepHashCode";
            return Optional.of("Arrays." + name + " обрабатывает только внешний массив. Для учёта содержимого"
                    + " вложенных массивов используйте " + alternative);
        }
        return Optional.empty();
    }

    // В раннем выходе или составном условии сравнение ссылок часто служит быстрой проверкой.
    public boolean isArrayIdentityResult(BinaryExpr comparison) {
        if (comparison.getOperator() != BinaryExpr.Operator.EQUALS
                && comparison.getOperator() != BinaryExpr.Operator.NOT_EQUALS) {
            return false;
        }
        Expression left = Nodes.unwrap(comparison.getLeft());
        Expression right = Nodes.unwrap(comparison.getRight());
        if (!left.isNameExpr() || !right.isNameExpr() || left.equals(right)
                || !(comparison.getParentNode().orElse(null) instanceof ReturnStmt)
                || !isArray(left) || !arrayType(left).equals(arrayType(right))) {
            return false;
        }
        Node first = LocalTypes.findDeclaration(left).orElse(null);
        Node second = LocalTypes.findDeclaration(right).orElse(null);
        MethodDeclaration method = comparison.findAncestor(MethodDeclaration.class).orElse(null);
        if (!(first instanceof Parameter) || !(second instanceof Parameter) || method == null
                || first.getParentNode().orElse(null) != method || second.getParentNode().orElse(null) != method) {
            return false;
        }
        String name = method.getNameAsString().toLowerCase(Locale.ROOT);
        return !name.contains("identity") && !name.contains("identical") && !name.contains("reference")
                && method.getBody().filter(body -> body.getStatements().size() == 1).isPresent();
    }

    public Optional<Expression> convertedArray(MethodCallExpr call) {
        boolean objects = switch (call.getNameAsString()) {
            case "hashCode", "toString" -> MethodCalls.isStaticCallOn(call, "java.util.Objects");
            default -> false;
        };
        boolean string = call.getNameAsString().equals("valueOf") && MethodCalls.isStaticCallOn(call, "java.lang.String");
        boolean print = (call.getNameAsString().equals("print") || call.getNameAsString().equals("println"))
                && call.getScope().map(Object::toString)
                .filter(name -> name.equals("System.out") || name.equals("System.err")).isPresent();
        if (!objects && !string && !print) {
            return Optional.empty();
        }
        Expression argument = call.getArgument(0);
        // Для char[] у PrintStream и String.valueOf есть специальные перегрузки.
        return Optional.ofNullable(ArrayTextArguments.renderedArray(argument, !objects));
    }

    public String suggestion(String method, Expression expression) {
        String replacement = REPLACEMENTS.get(method);
        if (arrayType(expression).endsWith("[][]")) {
            replacement = replacement.replace("Arrays." + method, "Arrays.deep"
                    + Character.toUpperCase(method.charAt(0)) + method.substring(1));
        }
        return "Массив '" + expression + "' использует " + method + " класса Object."
                + " Для работы с содержимым используйте " + replacement;
    }

    public boolean isString(Expression expression) {
        return LocalTypes.typeOf(expression).filter("String"::equals).isPresent();
    }

    public String arrayType(Expression expression) {
        return ArrayTextArguments.type(expression);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    private boolean isArray(Expression scope) {
        return arrayType(scope).endsWith(ARRAY_SUFFIX);
    }
}
