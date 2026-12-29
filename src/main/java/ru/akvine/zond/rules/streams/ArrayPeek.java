package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import ru.akvine.zond.rules.support.ConstantEvaluator;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.FactoryInputs;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalArraySnapshot;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Один последовательный проход JDK. peek видит текущий элемент после чтения ячейки, до следующего чтения. */
public final class ArrayPeek {
    private static final Set<String> ORDERED = Set.of("boxed", "asLongStream", "asDoubleStream", "sequential");
    private static final Set<String> PRIMITIVE = Set.of("IntStream", "LongStream", "DoubleStream");

    private ArrayPeek() {
    }

    public static StreamValues execute(MethodCallExpr peek, MethodCallExpr terminal) {
        if (peek.getArguments().size() != 1 || !(Nodes.unwrap(peek.getArgument(0)) instanceof LambdaExpr action)
                || action.getParameters().size() != 1 || !ordered(peek, terminal)
                || !(peek.getScope().map(Nodes::unwrap).orElse(null) instanceof MethodCallExpr source)) {
            return null;
        }
        AssignExpr write = assignment(action);
        if (write == null || write.getOperator() != AssignExpr.Operator.ASSIGN
                || !(Nodes.unwrap(write.getTarget()) instanceof ArrayAccessExpr cell)) {
            return null;
        }
        boolean array = source.getNameAsString().equals("stream") && LibrarySymbols.on(source, "java.util.Arrays");
        boolean of = source.getNameAsString().equals("of") && source.getArguments().size() == 1;
        boolean generic = of && LibrarySymbols.on(source, "java.util.stream.Stream");
        if (array ? source.getArguments().size() != 1 && source.getArguments().size() != 3
                : !generic && !(of && PRIMITIVE.stream().anyMatch(type -> LibrarySymbols.on(source, "java.util.stream." + type)))) {
            return null;
        }
        Expression input = source.getArgument(0);
        Node origin = LocalTypes.aliasRoot(input).orElse(null);
        if (origin == null || LocalTypes.aliasRoot(cell.getName()).orElse(null) != origin) {
            return null;
        }
        FactoryInputs inputs = FactoryInputs.array(input, generic ? source : null, terminal, action);
        StreamValues original = StreamValues.of(inputs, "");
        if (original == null || original.values().size() > 128) {
            return null;
        }
        int size = original.values().size();
        int index = LocalArraySnapshot.index(cell.getIndex(), size, target -> LocalTypes.aliasRoot(target).orElse(null) == origin);
        if (index < 0 || index >= size) {
            return null;
        }
        Long start = 0L;
        Long end = (long) size;
        if (source.getArguments().size() == 3) {
            start = ConstantOperations.number(source.getArgument(1));
            end = ConstantOperations.number(source.getArgument(2));
        }
        if (start == null || end == null || start < 0 || end < start || end > size) {
            return null;
        }
        List<Object> cells = new ArrayList<>(original.values());
        List<Object> observed = new ArrayList<>();
        for (int position = start.intValue(); position < end; position++) {
            Object value = cells.get(position);
            observed.add(value);
            Object replacement = ConstantEvaluator.bound(action.getParameter(0), value).value(write.getValue()).orElse(null);
            if (replacement == null) {
                return null;
            }
            cells.set(index, FactoryInputs.convert(replacement, inputs.component()));
        }
        // Использование peek для изменения источника сохраняет отдельное предупреждение о побочном эффекте.
        return new StreamValues(observed, false, true);
    }

    public static boolean ordered(MethodCallExpr peek, MethodCallExpr terminal) {
        Expression current = terminal.getScope().map(Nodes::unwrap).orElse(null);
        while (current instanceof MethodCallExpr call) {
            if (call == peek) {
                return true;
            }
            if (!ORDERED.contains(call.getNameAsString())) {
                return false;
            }
            current = call.getScope().map(Nodes::unwrap).orElse(null);
        }
        return false;
    }

    public static AssignExpr assignment(LambdaExpr lambda) {
        Expression operation = lambda.getExpressionBody().orElse(null);
        if (lambda.getBody() instanceof BlockStmt block && block.getStatements().size() == 1
                && block.getStatement(0).isExpressionStmt()) {
            operation = block.getStatement(0).asExpressionStmt().getExpression();
        }
        return operation != null && Nodes.unwrap(operation) instanceof AssignExpr result ? result : null;
    }
}
