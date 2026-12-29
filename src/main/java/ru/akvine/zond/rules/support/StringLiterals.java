package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import lombok.experimental.UtilityClass;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.SourceIndexes;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@UtilityClass
public class StringLiterals {
    private static final SourceIndexes.Key<List<LiteralText>> COMPLETE = new SourceIndexes.Key<>();

    /**
     * Строка, текст которой известен целиком: литерал либо конкатенация одних литералов
     */
    public record LiteralText(Node node, String text) {
    }

    /**
     * @return все строки файла, собранные только из литералов. Строки, к которым приклеиваются переменные,
     * сюда не попадают: их полный текст по коду не узнать
     */
    public List<LiteralText> findComplete(SourceFile source) {
        return source.indexed(COMPLETE, file -> List.copyOf(collect(file.nodesOf(Expression.class))));
    }

    public List<LiteralText> findComplete(Node root) {
        return collect(root.findAll(Expression.class));
    }

    public List<LiteralText> collect(List<Expression> expressions) {
        List<LiteralText> literals = new ArrayList<>();
        for (Expression expression : expressions) {
            boolean isString = expression.isStringLiteralExpr() || expression.isTextBlockLiteralExpr();
            boolean isConcatenation = expression.isBinaryExpr()
                    && expression.asBinaryExpr().getOperator() == BinaryExpr.Operator.PLUS;
            if ((isString || isConcatenation) && !isPartOfConcatenation(expression)) {
                textOf(expression).ifPresent(text -> literals.add(new LiteralText(expression, text)));
            }
        }
        return literals;
    }

    /**
     * @return текст выражения, если оно состоит только из строковых литералов
     */
    public Optional<String> textOf(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (value.isStringLiteralExpr()) {
            return Optional.of(value.asStringLiteralExpr().asString());
        }
        if (value.isTextBlockLiteralExpr()) {
            return Optional.of(value.asTextBlockLiteralExpr().asString());
        }
        if (!(value instanceof BinaryExpr start) || start.getOperator() != BinaryExpr.Operator.PLUS) {
            return Optional.empty();
        }
        // Длинная конкатенация не требует рекурсии и копирования всех предыдущих префиксов.
        ArrayDeque<Expression> pending = new ArrayDeque<>();
        pending.push(value);
        StringBuilder text = new StringBuilder();
        while (!pending.isEmpty()) {
            Expression part = Nodes.unwrap(pending.pop());
            if (part instanceof BinaryExpr binary && binary.getOperator() == BinaryExpr.Operator.PLUS) {
                pending.push(binary.getRight());
                pending.push(binary.getLeft());
            } else if (part.isStringLiteralExpr()) {
                text.append(part.asStringLiteralExpr().asString());
            } else if (part.isTextBlockLiteralExpr()) {
                text.append(part.asTextBlockLiteralExpr().asString());
            } else {
                return Optional.empty();
            }
        }
        return Optional.of(text.toString());
    }

    // "a" + b + "c" разбирается как ("a" + b) + "c": берем только самое внешнее выражение
    private boolean isPartOfConcatenation(Expression expression) {
        Node parent = expression.getParentNode().orElse(null);
        while (parent instanceof EnclosedExpr) {
            parent = parent.getParentNode().orElse(null);
        }
        return parent instanceof BinaryExpr binary && binary.getOperator() == BinaryExpr.Operator.PLUS;
    }
}
