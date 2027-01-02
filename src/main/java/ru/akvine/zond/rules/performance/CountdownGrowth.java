package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.WhileStmt;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.IterationIndex;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

/** Когда длина изначально равна нулю, она не достигнет положительного порога без первой записи. */
public enum CountdownGrowth {
    POSSIBLE, LIMITED, INT_OVERFLOW, LONG_OVERFLOW;

    public static CountdownGrowth whenAtLeast(IterationIndex index, Expression threshold, Node write) {
        if (index == null || index.ascending() || index.descendingLimit() < 0
                || !index.stable(threshold) || !startsAtDeclaration(index)) {
            return POSSIBLE;
        }
        Expression start = index.counter().getInitializer().map(Nodes::unwrap).orElse(null);
        if (threshold.equals(start)) {
            // При n == 0 возможна одна итерация, при n < 0 цикл не начнётся.
            return LIMITED;
        }
        if (!(start instanceof BinaryExpr subtraction) || subtraction.getOperator() != BinaryExpr.Operator.MINUS
                || !Nodes.unwrap(subtraction.getLeft()).equals(threshold) || IterationIndex.numeric(subtraction.getRight()) != 1) {
            return POSSIBLE;
        }
        Expression source = LocalTypes.initialExpression(threshold);
        if (knownSize(source)) {
            return LIMITED;
        }
        String type = LocalTypes.typeOf(threshold).orElse("");
        Expression step = Nodes.unwrap(subtraction.getRight());
        boolean wide = step.isLongLiteralExpr() || LocalTypes.typeOf(step)
                .filter(name -> name.equals("long") || name.equals("Long")).isPresent();
        // Вычисляем ширину именно вычитания. long i = n - 1 при int n сохраняет переполнение int.
        return switch (type) {
            case "Byte", "Short", "byte", "short" -> LIMITED;
            case "int", "Integer" -> wide ? LIMITED : signed(write, threshold, Integer.MIN_VALUE, INT_OVERFLOW);
            case "long", "Long" -> signed(write, threshold, Long.MIN_VALUE, LONG_OVERFLOW);
            default -> POSSIBLE;
        };
    }

    private static boolean startsAtDeclaration(IterationIndex index) {
        if (index.loop() instanceof WhileStmt loop) {
            return loop.getParentNode().orElse(null) instanceof BlockStmt block
                    && IterationIndex.preceding(block, loop) == index.counter().getParentNode()
                    .flatMap(Node::getParentNode).orElse(null);
        }
        return index.loop() instanceof ForStmt;
    }

    private static boolean knownSize(Expression source) {
        if (source.isFieldAccessExpr() && source.asFieldAccessExpr().getNameAsString().equals("length")) {
            return LibraryTypes.declared(source.asFieldAccessExpr().getScope()).filter(type -> type.isArrayType()).isPresent();
        }
        return source instanceof MethodCallExpr call && call.getNameAsString().equals("size")
                && call.getArguments().isEmpty() && call.getScope().filter(LinearSources::isCollection).isPresent();
    }

    private static CountdownGrowth signed(Node write, Expression threshold, long minimum, CountdownGrowth risk) {
        if (ConstantValues.evaluate(threshold).filter(value -> value instanceof Number number
                && number.longValue() != minimum).isPresent()) {
            return LIMITED;
        }
        Node declared = LocalTypes.findDeclaration(threshold).orElse(null);
        if (declared != null && Guards.guardedByBranch(write,
                (expression, truth) -> excludes(expression, truth, declared, minimum))) {
            return LIMITED;
        }
        return risk;
    }

    /** Проверяем достижимость интересующего нас значения, включая обращённые сравнения и ранний выход. */
    private static boolean excludes(Expression expression, boolean truth, Node declared, long minimum) {
        if (!(expression instanceof BinaryExpr test)) {
            return false;
        }
        boolean left = LocalTypes.findDeclaration(Nodes.unwrap(test.getLeft())).orElse(null) == declared;
        if (!left && LocalTypes.findDeclaration(Nodes.unwrap(test.getRight())).orElse(null) != declared) {
            return false;
        }
        Object value = ConstantValues.evaluate(left ? test.getRight() : test.getLeft()).orElse(null);
        if (!(value instanceof Number number) || number instanceof Double || number instanceof Float) {
            return false;
        }
        long first = left ? minimum : number.longValue();
        long second = left ? number.longValue() : minimum;
        return switch (test.getOperator()) {
            case LESS -> (first < second) != truth;
            case LESS_EQUALS -> (first <= second) != truth;
            case GREATER -> (first > second) != truth;
            case GREATER_EQUALS -> (first >= second) != truth;
            case EQUALS -> (first == second) != truth;
            case NOT_EQUALS -> (first != second) != truth;
            default -> false;
        };
    }
}
