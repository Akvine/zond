package ru.akvine.zond.rules.support.io;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.WhileStmt;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.ValueOrigins;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

public record StreamAvailability(List<Problem> problems) {
    private static final Pattern COPY = Pattern.compile("(?i)^(read|load|convert|copy|extract|encode|decode|"
            + "serialize|download|toByte|getByte|getContent|bytes).*");

    public record Problem(Node site, boolean unfilled, String detail) {
        public void report(Review scan) {
            scan.report(site, detail);
        }
    }

    public static List<Problem> of(Review scan) {
        return scan.context().indexes().module(StreamAvailability.class, () -> build(scan)).problems();
    }

    private static StreamAvailability build(Review scan) {
        List<Problem> result = new ArrayList<>();
        scan.calls("available").filter(call -> call.getArguments().isEmpty() && IoTypes.input(call))
                .filter(call -> !TestClasses.isInside(call))
                .forEach(call -> Evidence.method(call).filter(method -> !ConstantValues.isUnreachable(call, method))
                        .ifPresent(method -> inspect(call, method, result)));
        return new StreamAvailability(List.copyOf(result));
    }

    private static void inspect(MethodCallExpr available, MethodDeclaration method, List<Problem> result) {
        ValueOrigins values = new ValueOrigins(method);
        boolean exact = IoTypes.inMemory(available);
        for (ArrayCreationExpr array : method.findAll(ArrayCreationExpr.class)) {
            if (array.getLevels().size() != 1 || !array.getElementType().asString().equals("byte")
                    || array.getLevels().get(0).getDimension().map(values::source).orElse(null) != available
                    || ConstantValues.isUnreachable(array, method)) {
                continue;
            }
            if (returnsUnfilled(method, array, values)) {
                result.add(new Problem(array, true, "Размер получен через available(), но байты в массив не записаны. "
                        + "До возврата прочитайте данные из потока с учётом допустимого размера"));
                return;
            }
            if (!exact && readsInto(method, array, values)) {
                result.add(new Problem(available, false, "Массив для чтения рассчитан через available(). "
                        + "Даже у непустого потока оценка может быть нулевой"));
                return;
            }
        }
        if (exact) {
            return;
        }
        Expression stream = available.getScope().orElseThrow();
        for (MethodCallExpr read : method.findAll(MethodCallExpr.class)) {
            if (!Evidence.named(read, "readNBytes", "read") || ConstantValues.isUnreachable(read, method)
                    || read.getScope().filter(scope -> values.same(scope, stream)).isEmpty()) {
                continue;
            }
            if (Evidence.named(read, "readNBytes") && read.getArguments().size() == 1
                    && values.source(read.getArgument(0)) == available) {
                result.add(new Problem(available, false, "readNBytes(available()) может вернуть только часть содержимого. "
                        + "Используйте известную длину или читайте частями до конца потока с ограничением объёма"));
                return;
            }
            if (stopsReading(available, read)) {
                result.add(new Problem(available, false, "Условие цикла по available() может завершить чтение "
                        + "до конца потока. Для чтения до конца проверяйте результат read()"));
                return;
            }
        }
    }

    private static boolean returnsUnfilled(MethodDeclaration method, ArrayCreationExpr array, ValueOrigins values) {
        if (!COPY.matcher(method.getNameAsString()).matches() || !"byte[]".equals(method.getType().asString())) {
            return false;
        }
        for (ReturnStmt exit : method.findAll(ReturnStmt.class)) {
            if (exit.getExpression().map(values::source).orElse(null) != array || Nodes.isInNestedScope(exit, method)
                    || ConstantValues.isUnreachable(exit, method)) {
                continue;
            }
            if (method.findAll(NameExpr.class).stream().filter(name -> Evidence.between(array, name, exit))
                    .filter(name -> values.source(name) == array)
                    .noneMatch(StreamAvailability::mayFill)) {
                return true;
            }
        }
        return false;
    }

    private static boolean mayFill(NameExpr name) {
        Node parent = ValueOrigins.parent(name);
        return parent instanceof ArrayAccessExpr || parent instanceof ObjectCreationExpr
                || parent instanceof MethodCallExpr || parent instanceof AssignExpr assignment
                && !(assignment.getTarget().isNameExpr() && assignment.getTarget() != name)
                || parent instanceof VariableDeclarator declaration && !declaration.getType().isArrayType();
    }

    private static boolean readsInto(MethodDeclaration method, ArrayCreationExpr array, ValueOrigins values) {
        return method.findAll(MethodCallExpr.class).stream()
                .filter(call -> Evidence.named(call, "read", "readFully", "readNBytes"))
                .anyMatch(call -> !call.getArguments().isEmpty() && values.source(call.getArgument(0)) == array
                        && Evidence.before(array, call) && Nodes.enclosingLoop(call).isEmpty());
    }

    private static boolean stopsReading(MethodCallExpr available, MethodCallExpr read) {
        if (!(ValueOrigins.parent(available) instanceof BinaryExpr test)) {
            return false;
        }
        boolean left = Nodes.unwrap(test.getLeft()) == available;
        Expression other = left ? test.getRight() : test.getLeft();
        boolean testsAvailability = switch (test.getOperator()) {
            case NOT_EQUALS -> ValueOrigins.number(other) == 0;
            case GREATER -> left && ValueOrigins.number(other) == 0;
            case LESS -> !left && ValueOrigins.number(other) == 0;
            default -> false;
        };
        if (!testsAvailability) {
            return false;
        }
        Node parent = ValueOrigins.parent(test);
        return parent instanceof WhileStmt loop && Nodes.isInside(read, loop.getBody())
                || parent instanceof ForStmt counted && counted.getCompare().map(Nodes::unwrap).orElse(null) == test
                && Nodes.isInside(read, counted.getBody());
    }
}
