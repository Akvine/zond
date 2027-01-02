package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import static ru.akvine.zond.rules.support.privacy.PrivateValue.SAFE;

/** Полное значение, возможный фрагмент и доказанно пустая строка имеют разные последствия для журнала. */
public final class TextDisclosure {
    private static final Set<String> SLICES = Set.of("substring", "subSequence", "charAt", "codePointAt",
            "codePointBefore", "repeat");

    private TextDisclosure() {
    }

    public static boolean zero(Expression input) {
        return Long.valueOf(0).equals(ConstantOperations.number(input));
    }

    public static boolean same(Expression first, Expression second) {
        Expression left = Nodes.unwrap(first);
        Expression right = Nodes.unwrap(second);
        if (left == right) {
            return true;
        }
        if (left.isNameExpr() && right.isNameExpr()) {
            Node declaration = LocalTypes.aliasRoot(left).orElse(null);
            if (declaration == null || LocalTypes.aliasRoot(right).orElse(null) != declaration
                    || ConstantValues.isReassigned(declaration)) {
                return false;
            }
            return !(declaration instanceof VariableDeclarator variable)
                    || !(variable.getParentNode().orElse(null) instanceof FieldDeclaration field) || field.isFinal();
        }
        return ConstantValues.evaluate(first)
                .filter(value -> ConstantValues.evaluate(second).filter(value::equals).isPresent()).isPresent();
    }

    public static boolean length(Expression limit, Expression text) {
        return Nodes.unwrap(limit) instanceof MethodCallExpr call && call.getNameAsString().equals("length")
                && call.getArguments().isEmpty() && call.getScope().filter(receiver -> same(receiver, text)).isPresent();
    }

    public static boolean emptyString(ObjectCreationExpr creation) {
        if (!creation.getType().getNameAsString().equals("String") || creation.getArguments().size() < 3) {
            return false;
        }
        if (creation.getArguments().size() == 4 && LocalTypes.typeOf(creation.getArgument(3))
                .filter("int"::equals).isPresent()) {
            return zero(creation.getArgument(3));
        }
        return zero(creation.getArgument(2));
    }

    public static boolean emptyCopy(MethodCallExpr method) {
        String name = method.getNameAsString();
        return name.equals("copyOf") && method.getArguments().size() >= 2 && zero(method.getArgument(1))
                || name.equals("copyOfRange") && method.getArguments().size() >= 3
                && same(method.getArgument(1), method.getArgument(2));
    }

    public static Optional<PrivateValue> result(MethodCallExpr method, Function<Expression, PrivateValue> evaluate) {
        String name = method.getNameAsString();
        if ((name.equals("copyValueOf") || name.equals("valueOf")) && method.getArguments().size() == 3
                && LibrarySymbols.on(method, "java.lang.String") && zero(method.getArgument(2))) {
            return Optional.of(SAFE);
        }
        if (!SLICES.contains(name) || method.getArguments().isEmpty() || method.getScope().isEmpty()) {
            return Optional.empty();
        }
        Expression source = Nodes.unwrap(method.getScope().get());
        if (!source.isStringLiteralExpr() && !source.isTextBlockLiteralExpr()
                && !LibraryTypes.matches(source, Set.of("String", "CharSequence", "CharBuffer"))) {
            return Optional.empty();
        }
        Expression first = method.getArgument(0);
        if (name.equals("repeat")) {
            return Optional.of(zero(first) ? SAFE : evaluate.apply(source).indirect(false));
        }
        if (name.equals("substring") || name.equals("subSequence")) {
            Expression end = method.getArguments().size() == 2 ? method.getArgument(1) : null;
            boolean toEnd = end == null || length(end, source);
            if (end != null && same(first, end) || toEnd && length(first, source)) {
                return Optional.of(SAFE);
            }
            if (zero(first) && toEnd) {
                return Optional.of(evaluate.apply(source).indirect(false));
            }
        }
        return Optional.of(evaluate.apply(source).tentative());
    }
}
