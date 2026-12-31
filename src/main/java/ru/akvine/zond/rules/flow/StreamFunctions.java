package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;

/** Преобразования, сохраняющие известные элементы и порядок конечного потока. */
public final class StreamFunctions {
    private StreamFunctions() {
    }

    public static Expression returned(LambdaExpr lambda) {
        if (lambda.getBody() instanceof BlockStmt block) {
            if (block.getStatements().size() == 1 && block.getStatement(0) instanceof ReturnStmt result) {
                return result.getExpression().orElse(null);
            }
            return null;
        }
        return lambda.getExpressionBody().orElse(null);
    }

    public static boolean identity(Expression expression) {
        Expression function = ConstantOperations.stableSource(expression);
        if (function instanceof MethodCallExpr call) {
            return call.getNameAsString().equals("identity") && call.getArguments().isEmpty()
                    && LibrarySymbols.qualified(call, "java.util.function.Function");
        }
        if (function instanceof LambdaExpr lambda && lambda.getParameters().size() == 1) {
            Expression result = returned(lambda);
            return result != null && Nodes.unwrap(result).isNameExpr()
                    && Nodes.unwrap(result).asNameExpr().getNameAsString().equals(lambda.getParameter(0).getNameAsString());
        }
        return false;
    }

    public static boolean emptyConsumer(Expression expression) {
        return ConstantOperations.stableSource(expression) instanceof LambdaExpr lambda
                && lambda.getParameters().size() == 1
                && lambda.getBody() instanceof BlockStmt block && block.getStatements().isEmpty();
    }

    /** Для distinct равенство строк и null определено, типы числовых обёрток могут различаться. */
    public static SequenceOps.Result distinct(Sequence source) {
        Sequence set = Containers.asSet(new Sequence(Sequence.Kind.LIST, source.values()));
        return set == null ? null : SequenceOps.Result.items(source.kind(), set.values());
    }

    public static SequenceOps.Result prefix(Sequence source, MethodCallExpr call, SequenceOps.Mapper mapper) {
        List<FlowValue> items = source.values();
        if (source.kind() == Sequence.Kind.UNORDERED_STREAM && items.size() > 1) {
            return null;
        }
        int count = 0;
        for (FlowValue element : items) {
            SequenceOps.Result match = mapper.apply(call.getArgument(0), element);
            if (match == null || !match.scalar().isConstant()) {
                return null;
            }
            if (!match.scalar().isConstant(1)) {
                break;
            }
            count++;
        }
        boolean take = call.getNameAsString().equals("takeWhile");
        return SequenceOps.Result.items(source.kind(), take ? items.subList(0, count) : items.subList(count, items.size()));
    }
}
