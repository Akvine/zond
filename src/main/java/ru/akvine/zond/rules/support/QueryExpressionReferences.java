package ru.akvine.zond.rules.support;

import org.springframework.expression.spel.SpelNode;
import org.springframework.expression.spel.ast.CompoundExpression;
import org.springframework.expression.spel.ast.Elvis;
import org.springframework.expression.spel.ast.Indexer;
import org.springframework.expression.spel.ast.IntLiteral;
import org.springframework.expression.spel.ast.OpAnd;
import org.springframework.expression.spel.ast.OpMinus;
import org.springframework.expression.spel.ast.OpOr;
import org.springframework.expression.spel.ast.Projection;
import org.springframework.expression.spel.ast.Selection;
import org.springframework.expression.spel.ast.Ternary;
import org.springframework.expression.spel.ast.VariableReference;
import org.springframework.expression.spel.standard.SpelExpressionParser;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/** Разбирает SpEL без вычисления. Индекс аргумента метода и индекс элемента внутри аргумента имеют разный смысл. */
public final class QueryExpressionReferences {
    private static final SpelExpressionParser PARSER = new SpelExpressionParser();
    private static final int MAX_LENGTH = 4096;
    private static final int MAX_DEPTH = 64;

    private final Set<String> names = new LinkedHashSet<>();
    private final Set<Integer> positions = new LinkedHashSet<>();
    private final Set<Integer> required = new LinkedHashSet<>();
    private boolean complete = true;

    public void inspect(String text) {
        if (text.isBlank() || text.length() > MAX_LENGTH) {
            complete = false;
            return;
        }
        try {
            visit(PARSER.parseRaw(text).getAST(), true, true, 0);
        } catch (RuntimeException | StackOverflowError failed) {
            // В неполном выражении нельзя доказать, что часть аргументов не используется.
            complete = false;
        }
    }

    public boolean complete() {
        return complete;
    }

    public boolean references(String name, int methodIndex) {
        return names.contains(name) || positions.contains(methodIndex);
    }

    public Set<String> names() {
        return Collections.unmodifiableSet(names);
    }

    public Set<Integer> requiredPositions() {
        return Collections.unmodifiableSet(required);
    }

    public void visit(SpelNode node, boolean root, boolean necessary, int depth) {
        if (depth > MAX_DEPTH) {
            complete = false;
            return;
        }
        if (node instanceof CompoundExpression) {
            compound(node, root, necessary, depth);
            return;
        }
        if (node instanceof VariableReference variable) {
            if (isRoot(variable, root)) {
                complete = false; // Метод может получить весь массив целиком.
            } else {
                names.add(variable.toStringAST().substring(1));
            }
            return;
        }
        if (root && node instanceof Indexer) {
            index(node, necessary);
        }
        boolean selection = node instanceof Projection || node instanceof Selection;
        boolean conditional = node instanceof Ternary || node instanceof Elvis || node instanceof OpAnd || node instanceof OpOr;
        for (int i = 0; i < node.getChildCount(); i++) {
            boolean requiredChild = necessary && !selection && (i == 0 || !conditional);
            visit(node.getChild(i), root && !selection, requiredChild, depth + 1);
        }
    }

    public void compound(SpelNode expression, boolean root, boolean necessary, int depth) {
        SpelNode first = expression.getChild(0);
        boolean explicitRoot = isRoot(first, root);
        if (!explicitRoot) {
            visit(first, root, necessary, depth + 1);
        } else if (expression.getChildCount() == 1 || !(expression.getChild(1) instanceof Indexer)) {
            complete = false;
        }
        for (int i = 1; i < expression.getChildCount(); i++) {
            SpelNode step = expression.getChild(i);
            // #root[1][2] обращается к аргументу 1. Индекс 2 относится к его содержимому.
            boolean methodIndex = explicitRoot && i == 1;
            visit(step, step instanceof Indexer ? methodIndex : root, necessary, depth + 1);
        }
    }

    public static boolean isRoot(SpelNode node, boolean root) {
        return node instanceof VariableReference variable
                && (variable.toStringAST().equals("#root") || root && variable.toStringAST().equals("#this"));
    }

    public void index(SpelNode node, boolean necessary) {
        SpelNode value = node.getChild(0);
        boolean negative = value instanceof OpMinus && value.getChildCount() == 1;
        if (negative) {
            value = value.getChild(0);
        }
        if (value instanceof IntLiteral literal && literal.getLiteralValue().getValue() instanceof Integer number) {
            int position = negative ? -number : number;
            positions.add(position);
            if (necessary) {
                required.add(position);
            }
        } else {
            complete = false;
        }
    }
}
