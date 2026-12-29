package ru.akvine.zond.rules.support.text;

import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.OptionalTransform;

import java.util.Optional;
import java.util.PrimitiveIterator;

/** Проверка коротких известных строк через chars/codePoints. Произвольные предикаты не исполняются. */
public final class CharacterTests {
    private static final int MAX_LENGTH = 128;

    private CharacterTests() {
    }

    public static Optional<Boolean> all(MethodCallExpr test, ArgumentFacts facts) {
        if (test.getArguments().size() != 1 || !(test.getScope().orElse(null) instanceof MethodCallExpr source)
                || !source.getArguments().isEmpty() || source.getScope().isEmpty()) {
            return Optional.empty();
        }
        String method = source.getNameAsString();
        if (!method.equals("chars") && !method.equals("codePoints")) {
            return Optional.empty();
        }
        String input = facts.text(source.getScope().get());
        if (input == null || input.length() > MAX_LENGTH) {
            return Optional.empty();
        }
        PrimitiveIterator.OfInt characters = (method.equals("chars") ? input.chars() : input.codePoints()).iterator();
        Expression filter = Nodes.unwrap(test.getArgument(0));
        if (filter instanceof MethodReferenceExpr reference && reference.getIdentifier().equals("isDigit")
                && OptionalTransform.owner(reference, "java.lang.Character")) {
            while (characters.hasNext()) {
                if (!Character.isDigit(characters.nextInt())) {
                    return Optional.of(false);
                }
            }
            return Optional.of(true);
        }
        if (!(filter instanceof LambdaExpr lambda) || lambda.getParameters().size() != 1
                || lambda.getExpressionBody().isEmpty()) {
            return Optional.empty();
        }
        Parameter parameter = lambda.getParameter(0);
        Expression body = lambda.getExpressionBody().get();
        if (ConstantValues.isReassigned(parameter) || !simple(body, parameter, 0)) {
            return Optional.empty();
        }
        ArgumentFacts iteration = new ArgumentFacts();
        while (characters.hasNext()) {
            iteration.assumeValue(parameter, (long) characters.nextInt());
            Optional<Boolean> matches = iteration.condition(body);
            if (!matches.orElse(false)) {
                return matches;
            }
        }
        return Optional.of(true);
    }

    public static boolean simple(Expression expression, Parameter parameter, int depth) {
        if (depth >= 8) {
            return false;
        }
        Expression current = Nodes.unwrap(expression);
        if (current.isNameExpr()) {
            return LocalTypes.findDeclaration(current).orElse(null) == parameter;
        }
        if (current.isBinaryExpr()) {
            return simple(current.asBinaryExpr().getLeft(), parameter, depth + 1)
                    && simple(current.asBinaryExpr().getRight(), parameter, depth + 1);
        }
        return current.isCharLiteralExpr() || current.isIntegerLiteralExpr();
    }
}
